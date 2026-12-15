package net.geoprism.geoai.explorer.web.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import net.geoprism.geoai.explorer.core.config.AppProperties;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.InferenceConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.Tool;
import software.amazon.awssdk.services.bedrockruntime.model.ToolConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.ToolInputSchema;
import software.amazon.awssdk.services.bedrockruntime.model.ToolSpecification;

/**
 * CWBI-only, temporary: checks whether the model returns a tool call when it
 * is given a tool through Bedrock Converse directly, without the AgentCore
 * harness. Runs with the app's own credentials, since CloudShell users cannot
 * call Bedrock. Remove once the GovCloud tool-calling issue is understood.
 */
@RestController
@RequestMapping("/api/diagnostics")
public class DiagnosticsController
{
  @Autowired
  private AppProperties properties;

  @GetMapping("/converse-tools")
  public Map<String, Object> converseTools(@RequestParam(name = "model", required = false) String model)
  {
    String modelId = StringUtils.isNotBlank(model) ? model : properties.getBedrockModel();

    Map<String, Object> result = new LinkedHashMap<>();
    result.put("region", properties.getBedrockRegion().id());
    result.put("modelId", modelId);

    Tool tool = Tool.builder() //
        .toolSpec(ToolSpecification.builder() //
            .name("query") //
            .description("Runs a SPARQL SELECT query against the database and returns the results.") //
            .inputSchema(ToolInputSchema.builder() //
                .json(Document.mapBuilder() //
                    .putString("type", "object") //
                    .putDocument("properties", Document.mapBuilder() //
                        .putDocument("sparql", Document.mapBuilder().putString("type", "string").build()) //
                        .build()) //
                    .putList("required", List.of(Document.fromString("sparql"))) //
                    .build()) //
                .build()) //
            .build()) //
        .build();

    ConverseRequest request = ConverseRequest.builder() //
        .modelId(modelId) //
        .system(SystemContentBlock.fromText("You answer questions about a flood database. Always call the query tool to run SPARQL before answering.")) //
        .messages(Message.builder().role(ConversationRole.USER).content(ContentBlock.fromText("What flood scenarios do you have?")).build()) //
        .toolConfig(ToolConfiguration.builder().tools(tool).build()) //
        .inferenceConfig(InferenceConfiguration.builder().temperature(0f).maxTokens(1024).build()) //
        .build();

    try (BedrockRuntimeClient client = BedrockRuntimeClient.builder() //
        .region(properties.getBedrockRegion()) //
        .credentialsProvider(properties.getCredentialsProvider()) //
        .build())
    {
      ConverseResponse response = client.converse(request);

      result.put("stopReason", response.stopReasonAsString());
      result.put("content", response.output().message().content().stream().map(DiagnosticsController::describe).toList());

      if (response.usage() != null)
      {
        result.put("inputTokens", response.usage().inputTokens());
        result.put("outputTokens", response.usage().outputTokens());
      }
    }
    catch (Exception e)
    {
      result.put("error", e.getClass().getName() + ": " + e.getMessage());
    }

    return result;
  }

  private static String describe(ContentBlock block)
  {
    if (block.toolUse() != null)
    {
      return "toolUse " + block.toolUse().name() + " " + block.toolUse().input();
    }

    if (block.text() != null)
    {
      return "text: " + block.text();
    }

    if (block.reasoningContent() != null && block.reasoningContent().reasoningText() != null)
    {
      return "reasoning: " + block.reasoningContent().reasoningText().text();
    }

    return String.valueOf(block.type());
  }
}
