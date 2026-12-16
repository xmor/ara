package io.ara.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ara.core.agent.AgentConfig;
import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.SessionId;
import io.ara.core.common.AgentId;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaStore;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.runtime.llm.DelegatingLlmClient;
import io.ara.runtime.stubs.ScriptedLlmClient;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/**
 * {@code zoom_region} through the whole runtime: the model calls it on a document of the session, the crop
 * comes back in front of it, and the zoomed image enters the session so a later turn can still see it.
 */
class ZoomRegionRunTest {

    /** Records the messages of every model call, then answers from the script. */
    private static final class Recording extends DelegatingLlmClient {
        final List<List<LlmMessage>> calls = new CopyOnWriteArrayList<>();

        Recording(LlmClient script) { super(script); }

        @Override
        public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            calls.add(List.copyOf(messages));
            return super.complete(messages, context);
        }
    }

    private static final ToolRegistry NO_TOOLS = new ToolRegistry() {
        @Override public List<AraTool> resolveEnabled(List<String> ids) { return List.of(); }
        @Override public Optional<AraTool> findById(String id) { return Optional.empty(); }
        @Override public ToolResult execute(String id, String json) { return ToolResult.failure(id, "no such tool"); }
    };

    private static AgentConfig config(List<String> tools) {
        return AgentConfig.defaults().agentId(AgentId.of("a")).agentType("t").primaryLlm(LlmProfile.of("default"))
                .plannerStrategy("react").enabledTools(tools).maxIterations(5).maxConversationTurns(4).build();
    }

    /** A one-page PDF with a bar of ink, small enough that a 150 DPI page may misread what prints there. */
    private static byte[] pdfWithInk() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                content.setLineWidth(2f);
                content.moveTo(220, 420);
                content.lineTo(320, 420);
                content.stroke();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    /** The message carrying a tool's result; the text protocol sends it as a user turn, native calling as a tool message. */
    private static Optional<LlmMessage> observation(List<LlmMessage> call, String marker) {
        return call.stream().filter(m -> m.content() != null && m.content().contains(marker)
                && ("tool".equals(m.role()) || m.content().startsWith("Observation:"))).findFirst();
    }

    @Test
    void theModelZoomsARegionOfItsOwnDocument_andSeesTheCrop() throws Exception {
        MediaStore store = MediaStore.inMemory();
        MediaRef doc = store.put("document.pdf", "application/pdf", pdfWithInk());
        Recording llm = new Recording(ScriptedLlmClient.script()
                .thenToolCall("zoom_region",
                        "{\"media_id\":\"" + doc.shortId() + "\",\"page\":0,\"x1\":0.2,\"y1\":0.4,\"x2\":0.6,\"y2\":0.6}")
                .thenFinalAnswer("read the zoomed crop").build());
        try (AraRuntime runtime = AraRuntime.builder().llmClient(llm).toolRegistry(NO_TOOLS).mediaStore(store).build()) {
            var agent = runtime.createAgent(config(List.of("zoom_region")));
            AgentResponse response = agent.execute(AgentTask.of("read the date", List.of(doc)));

            assertTrue(response.isSuccess(), () -> String.valueOf(response.failureReason()));
            LlmMessage shown = observation(llm.calls.get(1), "Zoomed document").orElseThrow(
                    () -> new AssertionError(llm.calls.get(1).toString()));
            // The crop reaches the model as an image, not only as a line naming it. The name carries the
            // base name as the tool built it: PdfAsImagesLlmClient is not in the loop here (the model is
            // scripted, no real provider), so the tool names the crop after the document, extension stripped.
            assertEquals(1, shown.media().size(), "the crop must be placed in front of the model");
            assertEquals("document - page 1 zoom.png", shown.media().get(0).name());
            assertFalse(shown.media().get(0).isExternal(), "the crop is in the store, not a stranger's uri");
        }
    }

    @Test
    void theToolIsOfferedOnlyWhenTheAgentListsIt_andOnlyWhereThereIsAStore() throws Exception {
        MediaStore store = MediaStore.inMemory();
        Recording withTool = new Recording(ScriptedLlmClient.script().thenFinalAnswer("ok").build());
        Recording withoutListing = new Recording(ScriptedLlmClient.script().thenFinalAnswer("ok").build());
        Recording noStore = new Recording(ScriptedLlmClient.script().thenFinalAnswer("ok").build());

        assertTrue(catalogOf(withTool, store, List.of("zoom_region")).contains("zoom_region"));
        assertFalse(catalogOf(withoutListing, store, List.of()).contains("zoom_region"),
                "an agent that never listed it keeps the prompt it always had");
        assertFalse(catalogOf(noStore, MediaStore.noop(), List.of("zoom_region")).contains("zoom_region"),
                "with no store there is nothing to zoom");
    }

    private static String catalogOf(Recording llm, MediaStore store, List<String> tools) throws Exception {
        try (AraRuntime runtime = AraRuntime.builder().llmClient(llm).toolRegistry(NO_TOOLS).mediaStore(store).build()) {
            var agent = runtime.createAgent(config(tools));
            agent.execute(AgentTask.of("hi"));
        }
        return llm.calls.get(0).stream().map(LlmMessage::content).reduce("", (a, b) -> a + "\n" + b);
    }
}
