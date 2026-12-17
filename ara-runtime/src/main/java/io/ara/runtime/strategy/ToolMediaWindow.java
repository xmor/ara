package io.ara.runtime.strategy;

import io.ara.core.llm.LlmMessage;
import io.ara.runtime.media.ZoomRegionTool;

import java.util.ArrayList;
import java.util.List;

/**
 * Which tool-returned media a model call carries: those of the last block of tool results, plus
 * the most recent crops of {@code zoom_region}.
 *
 * <h2>Why a window, and why here</h2>
 * <p>An image costs tokens on every call that includes it, and a ReAct run makes a call per
 * iteration: an image returned at iteration 2 would be paid for again at iterations 3 to 15,
 * though the model has by then said what it saw. So the images of earlier blocks are left out of
 * the outgoing messages. The text of the tool message stays, including the {@code Attached:} line
 * that names the media, so the model still knows the image exists and can ask for it again with
 * {@code view_media}.
 *
 * <p>This is a pure function over the list about to be sent, applied after the list is rebuilt
 * from memory and before the adapter converts it. It is not in the adapter, which must not decide
 * what the history is, and not in memory, which keeps every media so a later turn, a checkpoint
 * and {@code view_media} can still reach them. Alternatives discarded: dropping media from memory
 * (irreversible, and breaks the session's visible set), and a per-adapter cutoff (each provider
 * would then show a different history for the same run).
 *
 * <h2>What is a block, and what is not touched</h2>
 * <p>A block is a maximal run of consecutive {@code "tool"} messages — the results of one assistant
 * turn's calls. The window keeps the media of the block that contains the <em>last</em> tool message
 * and strips those of every {@code "tool"} message before it. Messages of any other role are
 * returned as they are: a user's attachments stay visible for the whole turn, as before this
 * existed. A text-protocol observation (a {@code "user"} turn written when the call had no id to pair
 * with) is a user message to this function and is therefore not windowed; native tool calling, the
 * path media in tool results is designed for, is.
 *
 * <h2>The exception: zoom crops</h2>
 * <p>"The model has by then said what it saw" does not hold for zooming. A model re-reading a
 * document asks for crops in order to compare and combine them, and usually answers with tool
 * calls and no text until the end, so nothing it read is written down. With the last-block rule
 * each new crop takes the previous one away: the model zooms field A, then field B, finds A gone,
 * zooms A again, finds B gone, and alternates until it runs out of iterations. So the media of
 * earlier {@code zoom_region} results stay as long as the crops carried, counted from the newest,
 * are at most {@link #MAX_ZOOM_CROPS}. A result is kept or stripped whole, and once one does not
 * fit every older one goes too, so what the model sees is always an unbroken tail of its zooms.
 *
 * <p><b>Thread-safety:</b> stateless; never mutates its input.
 */
final class ToolMediaWindow {

    private static final String TOOL_ROLE = "tool";

    /** How many zoom crops a call may carry from before the last block: two full calls of three regions. */
    static final int MAX_ZOOM_CROPS = 6;

    private ToolMediaWindow() {}

    /**
     * @param messages the messages about to be sent, oldest first
     * @return {@code messages} itself when there is nothing to strip, otherwise a copy in which the
     *         tool messages before the last block carry no media
     */
    static List<LlmMessage> apply(List<LlmMessage> messages) {
        int last = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (TOOL_ROLE.equals(messages.get(i).role())) {
                last = i;
                break;
            }
        }
        if (last < 0) {
            return messages;
        }
        int blockStart = last;
        while (blockStart > 0 && TOOL_ROLE.equals(messages.get(blockStart - 1).role())) {
            blockStart--;
        }
        int zoomCrops = 0;
        for (int i = blockStart; i <= last; i++) {
            if (isZoomResult(messages.get(i))) {
                zoomCrops += messages.get(i).media().size();
            }
        }
        List<LlmMessage> windowed = null;
        // Newest first: the zoom budget is spent on the most recent crops.
        for (int i = blockStart - 1; i >= 0; i--) {
            LlmMessage m = messages.get(i);
            if (TOOL_ROLE.equals(m.role()) && m.hasMedia()) {
                if (isZoomResult(m)) {
                    zoomCrops += m.media().size();
                    if (zoomCrops <= MAX_ZOOM_CROPS) {
                        continue;
                    }
                }
                if (windowed == null) {
                    windowed = new ArrayList<>(messages);
                }
                windowed.set(i, LlmMessage.tool(m.toolCallId(), m.toolName(), m.content()));
            }
        }
        return windowed != null ? windowed : messages;
    }

    private static boolean isZoomResult(LlmMessage m) {
        return ZoomRegionTool.TOOL_ID.equals(m.toolName()) && m.hasMedia();
    }
}
