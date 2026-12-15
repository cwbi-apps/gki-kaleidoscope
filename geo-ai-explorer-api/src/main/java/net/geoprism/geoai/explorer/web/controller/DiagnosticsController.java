package net.geoprism.geoai.explorer.web.controller;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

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
 */
@RestController
@RequestMapping("/api/diagnostics")
public class DiagnosticsController
{
  private static final Logger log           = LoggerFactory.getLogger(DiagnosticsController.class);

  private static final String SYSTEM_PROMPT = "You are a test assistant. Answer the user briefly.";

  private static final String LIST_PROMPT   = "List the exact names of every tool or function you can call. If you have none, say \"NO TOOLS\".";

  private static final String CALL_PROMPT   = "Call the diagnostic_echo tool with the text \"hello\".";

  @Autowired
  private AppProperties       properties;

  /**
   * One harness call per request (?test=list or ?test=call): each takes about
   * 30 seconds in CWBI, and two would pass the load balancer's 60 second
   * timeout. The result is also logged, in case the request times out anyway.
   */
  @GetMapping("/harness-tools")
  public Map<String, Object> harnessTools(@RequestParam(name = "test", defaultValue = "list") String test)
  {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("harnessArn", properties.getChatAgentHarnessArn());
    result.put("modelId", properties.getBedrockModel());
    result.put("test", test);
    result.put("result", run("call".equalsIgnoreCase(test) ? CALL_PROMPT : LIST_PROMPT));

    log.info("Harness tools diagnostic: {}", result);

    return result;
  }

  private Map<String, Object> run(String prompt)
  {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("prompt", prompt);

    List<String> events = new CopyOnWriteArrayList<>();
    StringBuilder text = new StringBuilder();
    StringBuilder reasoning = new StringBuilder();
    StringBuilder toolInput = new StringBuilder();
    List<String> toolUses = new CopyOnWriteArrayList<>();
    List<String> stopReasons = new CopyOnWriteArrayList<>();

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
        String type = delta == null ? "null" : String.valueOf(delta.type());
        events.add("delta[" + deltaEvent.contentBlockIndex() + "] " + type);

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
        events.add("metadata " + (metadata.usage() == null ? "" : "inputTokens=" + metadata.usage().inputTokens() + " outputTokens=" + metadata.usage().outputTokens()));
      }
      else
      {
        events.add(event.getClass().getSimpleName());
      }
    })).build();

    HarnessModelConfiguration model = HarnessModelConfiguration.builder() //
        .bedrockModelConfig(HarnessBedrockModelConfig.builder() //
            .modelId(properties.getBedrockModel()) //
            .apiFormat(HarnessBedrockApiFormat.CONVERSE_STREAM) //
            .temperature(0f) //
            .maxTokens(1024) //
            .build()) //
        .build();

    InvokeHarnessRequest.Builder request = InvokeHarnessRequest.builder() //
        .harnessArn(properties.getChatAgentHarnessArn()) //
        .runtimeSessionId(UUID.randomUUID().toString()) //
        .systemPrompt(HarnessSystemContentBlock.builder().text(SYSTEM_PROMPT).build()) //
        .messages(HarnessMessage.builder() //
            .role(HarnessConversationRole.USER) //
            .content(HarnessContentBlock.builder().text(prompt).build()) //
            .build()) //
        .tools(echoTool()) //
        .model(model);

    String endpoint = properties.getChatAgentHarnessEndpoint();

    if (endpoint != null && !endpoint.isBlank())
    {
      request.qualifier(endpoint);
    }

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
      result.put("error", e.getClass().getName() + ": " + e.getMessage());
    }

    result.put("millis", System.currentTimeMillis() - start);
    result.put("stopReasons", stopReasons);
    result.put("toolUses", toolUses);
    result.put("toolInput", toolInput.toString());
    result.put("text", text.toString());
    result.put("reasoning", reasoning.toString());
    result.put("events", events);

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
        .name("diagnostic_echo") //
        .config(config -> config.inlineFunction(function -> function //
            .description("Echoes the given text back. Used to test tool calling.") //
            .inputSchema(schema))) //
        .build();
  }
}
