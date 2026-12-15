package net.geoprism.geoai.explorer.web.controller;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.PreDestroy;
import net.geoprism.geoai.explorer.core.config.AppProperties;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreAsyncClient;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessBedrockApiFormat;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessBedrockModelConfig;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessContentBlock;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessContentBlockDelta;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessContentBlockStartEvent;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessContentBlockStopEvent;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessConversationRole;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessMessage;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessMessageStartEvent;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessMessageStopEvent;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessMetadataEvent;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessModelConfiguration;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessSystemContentBlock;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessTool;
import software.amazon.awssdk.services.bedrockagentcore.model.HarnessToolType;
import software.amazon.awssdk.services.bedrockagentcore.model.InvokeHarnessRequest;
import software.amazon.awssdk.services.bedrockagentcore.model.InvokeHarnessResponseHandler;

/**
 * CWBI-only, temporary: tells whether the AgentCore harness passes the tools
 * sent with a request to the model, and whether a tool call comes back. Uses a
 * neutral system prompt that names no tools and one decoy tool,
 * diagnostic_echo, so the model can only know the tool from the request.
 * Remove once the GovCloud tool-calling issue is understood.
 *
 * <pre>
 * GET /api/diagnostics/harness-tools                 one harness call (~30 s), parameters:
 *     test=list|call       ask for the tool names, or ask for a call (default list)
 *     prompt=...           any other user message instead
 *     allowed=a,b          send allowedTools with these names (omit to not send it)
 *     format=converse|responses|chat|none
 *                          API format of the model override; none sends no model
 *                          override, so the harness's own model applies (default converse)
 *     model=...            model id (default: bedrock.model for converse, and the same
 *                          id without its version suffix for responses and chat)
 *     tools=false          send no tools at all (a baseline for input tokens)
 * GET /api/diagnostics/harness-tools/matrix          runs every combination in the background
 * GET /api/diagnostics/harness-tools/matrix/{id}     results so far
 * </pre>
 */
@RestController
@RequestMapping("/api/diagnostics")
public class DiagnosticsController
{
  private static final Logger                            log           = LoggerFactory.getLogger(DiagnosticsController.class);

  private static final String                            TOOL_NAME     = "diagnostic_echo";

  private static final String                            SYSTEM_PROMPT = "You are a test assistant. Answer the user briefly.";

  private static final String                            LIST_PROMPT   = "List the exact names of every tool or function you can call. If you have none, say \"NO TOOLS\".";

  private static final String                            CALL_PROMPT   = "Call the diagnostic_echo tool with the text \"hello\".";

  private record Variant(String name, String prompt, boolean sendTools, List<String> allowedTools, String format, String modelId)
  {
  }

  private record MatrixRun(List<Variant> variants, Map<String, Map<String, Object>> results)
  {
  }

  @Autowired
  private AppProperties                                  properties;

  private final ExecutorService                          executor      = Executors.newFixedThreadPool(4);

  private final Map<String, MatrixRun>                   matrices      = new ConcurrentHashMap<>();

  @PreDestroy
  public void shutdown()
  {
    this.executor.shutdownNow();
  }

  @GetMapping("/harness-tools")
  public Map<String, Object> harnessTools( //
      @RequestParam(name = "test", defaultValue = "list") String test, //
      @RequestParam(name = "prompt", required = false) String prompt, //
      @RequestParam(name = "allowed", required = false) String allowed, //
      @RequestParam(name = "format", defaultValue = "converse") String format, //
      @RequestParam(name = "model", required = false) String model, //
      @RequestParam(name = "tools", defaultValue = "true") boolean tools)
  {
    String text = StringUtils.isNotBlank(prompt) ? prompt : "call".equalsIgnoreCase(test) ? CALL_PROMPT : LIST_PROMPT;
    List<String> allowedTools = allowed == null ? null : Arrays.stream(allowed.split(",")).map(String::trim).filter(StringUtils::isNotBlank).toList();

    Variant variant = new Variant("single", text, tools, allowedTools, format.toLowerCase(), StringUtils.isNotBlank(model) ? model : defaultModel(format));

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("harnessArn", properties.getChatAgentHarnessArn());
    result.put("result", run(variant));

    log.info("Harness tools diagnostic: {}", result);

    return result;
  }

  @GetMapping("/harness-tools/matrix")
  public Map<String, Object> startMatrix()
  {
    String id = UUID.randomUUID().toString();
    List<Variant> variants = matrixVariants();
    MatrixRun matrix = new MatrixRun(variants, new ConcurrentHashMap<>());

    this.matrices.put(id, matrix);

    for (Variant variant : variants)
    {
      this.executor.submit(() -> {
        Map<String, Object> result = run(variant);

        matrix.results().put(variant.name(), result);

        log.info("Harness tools diagnostic matrix {} [{}]: {}", id, variant.name(), result);
      });
    }

    Map<String, Object> response = new LinkedHashMap<>();
    response.put("id", id);
    response.put("runs", variants.size());
    response.put("results", "/api/diagnostics/harness-tools/matrix/" + id);
    response.put("note", "Runs 4 at a time, about 30 seconds each. Refresh the results URL until done is true.");

    return response;
  }

  @GetMapping("/harness-tools/matrix/{id}")
  public Map<String, Object> matrixResults(@PathVariable(name = "id") String id)
  {
    MatrixRun matrix = this.matrices.get(id);

    Map<String, Object> response = new LinkedHashMap<>();

    if (matrix == null)
    {
      response.put("error", "Unknown matrix id (the app may have restarted).");
      return response;
    }

    response.put("harnessArn", properties.getChatAgentHarnessArn());
    response.put("done", matrix.results().size() == matrix.variants().size());
    response.put("completed", matrix.results().size() + " of " + matrix.variants().size());

    // Summaries first, in matrix order, then the full results
    Map<String, Object> summaries = new LinkedHashMap<>();
    Map<String, Object> details = new LinkedHashMap<>();

    for (Variant variant : matrix.variants())
    {
      Map<String, Object> result = matrix.results().get(variant.name());

      summaries.put(variant.name(), result == null ? "running" : result.get("summary"));

      if (result != null)
      {
        details.put(variant.name(), result);
      }
    }

    response.put("summaries", summaries);
    response.put("details", details);

    return response;
  }

  private List<Variant> matrixVariants()
  {
    String converseModel = properties.getBedrockModel();
    String mantleModel = stripVersion(converseModel);

    List<Variant> variants = new ArrayList<>();

    // Baseline input tokens with no tools at all
    variants.add(new Variant("list | no tools | converse", LIST_PROMPT, false, null, "converse", converseModel));

    /*
     * Against a commercial harness, allowedTools ["*"] exposes every tool, the
     * request's included, while no exact name or other pattern matches a
     * request tool: ["diagnostic_echo"] filters out everything (~93 input
     * tokens, no tool call), which is what GovCloud does without allowedTools.
     */
    for (String[] format : new String[][] { { "converse", converseModel }, { "responses", mantleModel }, { "chat", mantleModel }, { "none", null } })
    {
      for (String allowed : new String[] { null, "*" })
      {
        for (String[] test : new String[][] { { "list", LIST_PROMPT }, { "call", CALL_PROMPT } })
        {
          String name = test[0] + " | " + (allowed == null ? "no allowedTools" : "allowedTools=" + allowed) + " | " + format[0];

          variants.add(new Variant(name, test[1], true, allowed == null ? null : List.of(allowed), format[0], format[1]));
        }
      }
    }

    // The exact tool name, which matches nothing in commercial
    variants.add(new Variant("call | allowedTools=diagnostic_echo | converse", CALL_PROMPT, true, List.of(TOOL_NAME), "converse", converseModel));

    return variants;
  }

  private String defaultModel(String format)
  {
    String model = properties.getBedrockModel();

    return "converse".equalsIgnoreCase(format) ? model : stripVersion(model);
  }

  /** openai.gpt-oss-120b-1:0 -> openai.gpt-oss-120b, the id the Mantle APIs use */
  private static String stripVersion(String modelId)
  {
    return modelId == null ? null : modelId.replaceFirst("-\\d+:\\d+$", "");
  }

  private static HarnessBedrockApiFormat apiFormat(String format)
  {
    return switch (format)
    {
      case "responses" -> HarnessBedrockApiFormat.RESPONSES;
      case "chat" -> HarnessBedrockApiFormat.CHAT_COMPLETIONS;
      default -> HarnessBedrockApiFormat.CONVERSE_STREAM;
    };
  }

  private Map<String, Object> run(Variant variant)
  {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("prompt", variant.prompt());
    result.put("tools", variant.sendTools() ? List.of(TOOL_NAME) : List.of());
    result.put("allowedTools", variant.allowedTools() == null ? "(not sent)" : variant.allowedTools());
    result.put("format", variant.format());
    result.put("modelId", "none".equals(variant.format()) ? "(no model override)" : variant.modelId());

    List<String> events = new CopyOnWriteArrayList<>();
    StringBuilder text = new StringBuilder();
    StringBuilder reasoning = new StringBuilder();
    StringBuilder toolInput = new StringBuilder();
    List<String> toolUses = new CopyOnWriteArrayList<>();
    List<String> stopReasons = new CopyOnWriteArrayList<>();
    List<Integer> inputTokens = new CopyOnWriteArrayList<>();

    InvokeHarnessResponseHandler handler = InvokeHarnessResponseHandler.builder().onEventStream(publisher -> publisher.subscribe(event -> {
      if (event instanceof HarnessMessageStartEvent)
      {
        events.add("messageStart");
      }
      else if (event instanceof HarnessContentBlockStartEvent start)
      {
        String tool = start.start() != null && start.start().toolUse() != null ? " toolUse=" + start.start().toolUse().name() : "";
        events.add("blockStart[" + start.contentBlockIndex() + "]" + tool);

        if (!tool.isEmpty())
        {
          toolUses.add(start.start().toolUse().name());
        }
      }
      else if (event instanceof HarnessContentBlockDeltaEvent deltaEvent)
      {
        HarnessContentBlockDelta delta = deltaEvent.delta();
        events.add("delta[" + deltaEvent.contentBlockIndex() + "] " + (delta == null ? "null" : String.valueOf(delta.type())));

        if (delta != null && delta.text() != null)
        {
          text.append(delta.text());
        }
        if (delta != null && delta.reasoningContent() != null && delta.reasoningContent().text() != null)
        {
          reasoning.append(delta.reasoningContent().text());
        }
        if (delta != null && delta.toolUse() != null && delta.toolUse().input() != null)
        {
          toolInput.append(delta.toolUse().input());
        }
      }
      else if (event instanceof HarnessContentBlockStopEvent stop)
      {
        events.add("blockStop[" + stop.contentBlockIndex() + "]");
      }
      else if (event instanceof HarnessMessageStopEvent stop)
      {
        events.add("messageStop " + stop.stopReasonAsString());
        stopReasons.add(stop.stopReasonAsString());
      }
      else if (event instanceof HarnessMetadataEvent metadata)
      {
        if (metadata.usage() != null)
        {
          inputTokens.add(metadata.usage().inputTokens());
        }

        events.add("metadata " + (metadata.usage() == null ? "" : "inputTokens=" + metadata.usage().inputTokens() + " outputTokens=" + metadata.usage().outputTokens()));
      }
      else
      {
        events.add(event.getClass().getSimpleName());
      }
    })).build();

    InvokeHarnessRequest.Builder request = InvokeHarnessRequest.builder() //
        .harnessArn(properties.getChatAgentHarnessArn()) //
        .runtimeSessionId(UUID.randomUUID().toString()) //
        .systemPrompt(HarnessSystemContentBlock.builder().text(SYSTEM_PROMPT).build()) //
        .messages(HarnessMessage.builder() //
            .role(HarnessConversationRole.USER) //
            .content(HarnessContentBlock.builder().text(variant.prompt()).build()) //
            .build());

    if (variant.sendTools())
    {
      request.tools(echoTool());
    }

    if (variant.allowedTools() != null)
    {
      request.allowedTools(variant.allowedTools());
    }

    if (!"none".equals(variant.format()))
    {
      request.model(HarnessModelConfiguration.builder() //
          .bedrockModelConfig(HarnessBedrockModelConfig.builder() //
              .modelId(variant.modelId()) //
              .apiFormat(apiFormat(variant.format())) //
              .temperature(0f) //
              .maxTokens(1024) //
              .build()) //
          .build());
    }

    String endpoint = properties.getChatAgentHarnessEndpoint();

    if (endpoint != null && !endpoint.isBlank())
    {
      request.qualifier(endpoint);
    }

    String error = null;
    long start = System.currentTimeMillis();

    try (BedrockAgentCoreAsyncClient client = BedrockAgentCoreAsyncClient.builder() //
        .region(properties.getBedrockRegion()) //
        .credentialsProvider(properties.getCredentialsProvider()) //
        .httpClientBuilder(NettyNioAsyncHttpClient.builder().readTimeout(Duration.ofMinutes(3))) //
        .build())
    {
      client.invokeHarness(request.build(), handler).get(3, TimeUnit.MINUTES);
    }
    catch (Exception e)
    {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      error = cause.getClass().getName() + ": " + cause.getMessage();
      result.put("error", error);
    }

    result.put("millis", System.currentTimeMillis() - start);
    result.put("stopReasons", stopReasons);
    result.put("toolUses", toolUses);
    result.put("toolInput", toolInput.toString());
    result.put("text", text.toString());
    result.put("reasoning", reasoning.toString());
    result.put("events", events);
    result.put("summary", error != null ? "ERROR " + StringUtils.abbreviate(error, 300) : //
        "stop=" + stopReasons + " toolUses=" + toolUses + " inputTokens=" + inputTokens + " text=\"" + StringUtils.abbreviate(text.toString().trim(), 120) + "\"");

    return result;
  }

  private static HarnessTool echoTool()
  {
    Document schema = Document.mapBuilder() //
        .putString("type", "object") //
        .putDocument("properties", Document.mapBuilder() //
            .putDocument("text", Document.mapBuilder().putString("type", "string").build()) //
            .build()) //
        .putList("required", List.of(Document.fromString("text"))) //
        .build();

    return HarnessTool.builder() //
        .type(HarnessToolType.INLINE_FUNCTION) //
        .name(TOOL_NAME) //
        .config(config -> config.inlineFunction(function -> function //
            .description("Echoes the given text back. Used to test tool calling.") //
            .inputSchema(schema))) //
        .build();
  }
}
