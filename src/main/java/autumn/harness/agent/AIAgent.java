package autumn.harness.agent;

import autumn.harness.agent.utils.TimeUtils;
import autumn.harness.message.Message;
import autumn.harness.message.MessageRole;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.*;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.apache.commons.lang3.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static autumn.harness.agent.prompt.PromptBuilder.DEFAULT_AGENT_IDENTITY;

/**
 * AI Agent with tool calling capabilities.
 * <p>
 * This class manages the conversation flow, tool execution, and response handling
 * for AI models that support function calling.
 */
public class AIAgent {

    private String baseUrl;
    private String apiKey;
    private String model;
    private boolean verboseLogging;
    private boolean quietMode;

    // Cached system prompt -- built once per session, only rebuilt on compression
    private String cachedSystemPrompt = null;

    public AIAgent(String baseUrl, String apiKey, String provider, String apiMode, String model, boolean verboseLogging, boolean quietMode) {
        this.baseUrl = baseUrl;
        this.model = model;
        this.apiKey = apiKey;

        this.verboseLogging = verboseLogging;
        this.quietMode = quietMode;
    }

    /**
     * Run a complete conversation with tool calling until completion.
     */
    public Map<String, String> runConversation(@Nonnull String userMessage,
                                               @Nullable String systemMessage) {

        // If the previous turn activated fallback, restore the primary
        // runtime so this turn gets a fresh attempt with the preferred model.
        // No-op when _fallback_activated is False (gateway, first turn, etc.).
//        restorePrimaryRuntime();

        List<Message> messages = new ArrayList<>();

        // Add user message
        messages.add(new Message(MessageRole.USER, userMessage));

        if (!quietMode) {
//            _print_preview = _summarize_user_message_for_log(user_message)
            safePrint("💬 Starting conversation: ...");
        }

        // ── System prompt (cached per session for prefix caching) ──
        // Built once on first call, reused for all subsequent calls.
        // Only rebuilt after context compression events (which invalidate
        // the cache and reload memory from disk).
        //
        // For continuing sessions (gateway creates a fresh AIAgent per
        // message), we load the stored system prompt from the session DB
        // instead of rebuilding.  Rebuilding would pick up memory changes
        // from disk that the model already knows about (it wrote them!),
        // producing a different system prompt and breaking the Anthropic
        // prefix cache.
        if (StringUtils.isBlank(cachedSystemPrompt)) {
            String storedPrompt = null;

            if (StringUtils.isNotBlank(storedPrompt)) {
                // Continuing session — reuse the exact system prompt from
                // the previous turn so the Anthropic cache prefix matches.
                cachedSystemPrompt = storedPrompt;
            } else {
                // First turn of a new session — build from scratch.
                cachedSystemPrompt = buildSystemPrompt(systemMessage);
            }
        }

        String activeSystemPrompt = cachedSystemPrompt;

        // Main conversation loop

        String finish_reason = "stop";
        ChatCompletion response = null;  // Guard against UnboundLocalError if all retries fail
        Object api_kwargs = null;  // Guard against UnboundLocalError in except handler

        // Prepare messages for API call
        // If we have an ephemeral system prompt, prepend it to the messages
        // Note: Reasoning is embedded in content via <think> tags for trajectory storage.
        // However, providers like Moonshot AI require a separate 'reasoning_content' field
        // on assistant messages with tool_calls. We handle both cases here.
        List<Message> apiMessage = new ArrayList<>();
        for (Message message : messages) {
            apiMessage.add(message);
        }

        // Build the final system message: cached prompt + ephemeral system prompt.
        // Ephemeral additions are API-call-time only (not persisted to session DB).
        // External recall context is injected into the user message, not the system
        // prompt, so the stable cache prefix remains unchanged.
        String effectiveSystem = StringUtils.isNotBlank(activeSystemPrompt) ? activeSystemPrompt : "";

        // NOTE: Plugin context from pre_llm_call hooks is injected into the
        // user message (see injection block above), NOT the system prompt.
        // This is intentional — system prompt modifications break the prompt
        // cache prefix.  The system prompt is reserved for Hermes internals.
        if (StringUtils.isNotBlank(effectiveSystem)) {
            apiMessage.add(0, new Message(MessageRole.SYSTEM, effectiveSystem));
        }

        LocalDateTime apiStartTime = LocalDateTime.now();

        try {
            Map<String, Object> apiParams = buildApiParams(apiMessage);

            response = (ChatCompletion) interruptibleApiCall(apiParams);


            Duration apiDuration = Duration.between(apiStartTime, LocalDateTime.now());

            if (!quietMode) {
                safePrint("⏱️  API call completed in %.2fs", apiDuration.toMillis() / 1000.0);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        String finalResponse = "";

        try {
            ChatCompletionMessage assistantMessage = response.choices().get(0).message();

            // Handle assistant response
            if (assistantMessage.content().isPresent() && !quietMode) {
                String assistantMessageContent = assistantMessage.content().get();
                if (verboseLogging)
                    safePrint("🤖 Assistant: %s", assistantMessageContent);
                else
                    safePrint("🤖 Assistant: %s%s", assistantMessageContent.substring(0, 100), assistantMessageContent.length() > 100 ? "..." : "");
            }

            if (assistantMessage.toolCalls().isPresent()) {
                if (!quietMode)
                    safePrint("🔧 Processing %d tool call(s)...", assistantMessage.toolCalls().get().size());

            } else {
                // No tool calls - this is the final response
                finalResponse = assistantMessage.content().orElse("");
            }

        } catch (Exception ignore) {
        }

        Map<String,String> result = new HashMap<>();
        result.put("finalResponse",finalResponse);
        result.put("lastReasoning",finish_reason);

        return result;
    }

    private Map<String, Object> buildApiParams(List<Message> apiMessage) {
        Map<String, Object> apiParams = new HashMap<>();

        apiParams.put("model", this.model);
        apiParams.put("messages", apiMessage);

        return apiParams;
    }

    private void restorePrimaryRuntime() {
    }

    /**
     * Assemble the full system prompt from all layers.
     * <p>
     * Called once per session (cached on cached_system_prompt) and only
     * rebuilt after context compression events. This ensures the system prompt
     * is stable across all turns in a session, maximizing prefix cache hits.
     *
     * @param systemPrompt
     * @return
     */
    private String buildSystemPrompt(String systemPrompt) {
        // Layers (in order):
        //   1. Agent identity — SOUL.md when available, else DEFAULT_AGENT_IDENTITY
        //   2. User / gateway system prompt (if provided)
        //   3. Persistent memory (frozen snapshot)
        //   4. Skills guidance (if skills tools are loaded)
        //   5. Context files (AGENTS.md, .cursorrules — SOUL.md excluded here when used as identity)
        //   6. Current date & time (frozen at build time)
        //   7. Platform-specific formatting hint

        List<String> promptParts = new ArrayList<>();

        // Try SOUL.md as primary identity (unless context files are skipped)
        boolean soulLoaded = false;

        if (!soulLoaded) {
            // Fallback to hardcoded identity
            promptParts.add(DEFAULT_AGENT_IDENTITY);
        }

        // Note: ephemeral_system_prompt is NOT included here. It's injected at
        // API-call time only so it stays out of the cached/stored system prompt.
        if (StringUtils.isNotBlank(systemPrompt))
            promptParts.add(systemPrompt);

        LocalDateTime now = TimeUtils.now();
        String timestampLine = "Conversation started: " + now.format(DateTimeFormatter.ofPattern("EEEE, MMMM dd, yyyy hh:mm a"));

        promptParts.add(timestampLine);

        return String.join("\n\n",
                promptParts.stream()
                        .map(String::trim)
                        .filter(StringUtils::isNotBlank)
                        .toList());
    }

    /**
     * Run the API call in a background thread so the main conversation loop
     * can detect interrupts without waiting for the full HTTP round-trip.
     * <p>
     * Each worker thread gets its own OpenAI client instance. Interrupts only
     * close that worker-local client, so retries and other requests never
     * inherit a closed transport.
     * <p>
     * Includes a stale-call detector: if no response arrives within the
     * configured timeout, the connection is killed and an error raised so
     * the main retry loop can try again with backoff / credential rotation /
     * provider fallback.
     */
    private Object interruptibleApiCall(Map<String, Object> apiParams) throws InterruptedException, Exception {

        AtomicReference<OpenAIClient> requestClientHolder = new AtomicReference<>();
        Map<String, Object> resultMap = new HashMap<>();

        Thread t = new Thread(() -> {
            try {
                List<Message> apiMessages = (List<Message>) apiParams.get("messages");

                List<ChatCompletionMessageParam> messages = apiMessages.stream().map(apiMessage -> {
                    String content = apiMessage.content();
                    return switch (apiMessage.role()) {
                        case USER ->
                                ChatCompletionMessageParam.ofUser(ChatCompletionUserMessageParam.builder().content(content).build());
                        case SYSTEM ->
                                ChatCompletionMessageParam.ofSystem(ChatCompletionSystemMessageParam.builder().content(content).build());
                        case AI -> null;
                    };
                }).toList();

                OpenAIClient client = createRequestOpenaiClient();
                requestClientHolder.set(client);
                ChatCompletion result = client
                        .chat()
                        .completions()
                        .create(ChatCompletionCreateParams
                                .builder()
                                .model((String) apiParams.get("model"))
                                .messages(messages)
                                .build());
                resultMap.put("response", result);
            } catch (Exception e) {
                resultMap.put("error", e);
            } finally {
                OpenAIClient requestClient = requestClientHolder.get();
                if (requestClient != null) {
                    closeRequestOpenaiClient(requestClient);
                }
            }
        });
        t.setDaemon(true);
        t.start();

        while (t.isAlive()) {
            t.join(300);

//            if (resultMap.get("error") == null && resultMap.get("response") == null) {
//                resultMap.put("error", new TimeoutException("Non-streaming API call timed out"));
//            }
        }

        if (resultMap.get("error") != null) {
            throw (Exception) resultMap.get("error");
        }

        return resultMap.get("response");
    }

    private OpenAIClient createRequestOpenaiClient() {

        OpenAIClient client = createOpenaiClient();
        return client;
    }

    private void closeRequestOpenaiClient(OpenAIClient client) {
        closeOpenaiClient(client);
    }

    private OpenAIClient createOpenaiClient() {
        OpenAIClient client = OpenAIOkHttpClient
                .builder()
                .baseUrl(this.baseUrl)
                .apiKey(this.apiKey)
                .build();
        return client;
    }

    private void closeOpenaiClient(OpenAIClient client) {
        client.close();
    }


    private void safePrint(String message, Object... args) {
        System.out.printf((message) + "%n", args);
    }
}
