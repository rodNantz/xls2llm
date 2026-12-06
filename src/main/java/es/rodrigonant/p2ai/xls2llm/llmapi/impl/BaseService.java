package es.rodrigonant.p2ai.xls2llm.llmapi.impl;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openai.client.OpenAIClient;
import com.openai.models.ChatModel;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionCreateParams.ResponseFormat;
import com.openai.models.chat.completions.StructuredChatCompletion;
import com.openai.models.chat.completions.StructuredChatCompletionCreateParams;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;

import es.rodrigonant.p2ai.xls2llm.llmapi.LLMService;
import es.rodrigonant.p2ai.xls2llm.model.Question;
import es.rodrigonant.p2ai.xls2llm.model.Request2LLM;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategoryCol;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategoryType;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategorizationResponse;
import es.rodrigonant.p2ai.xls2llm.model.classification.CommentRow;
import es.rodrigonant.p2ai.xls2llm.validation.ProjectProfileLoader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import jakarta.annotation.PostConstruct;

public abstract class BaseService implements LLMService {
	
	protected OpenAIClient client;
	protected String baseUrl;
	@Autowired
	private ProjectProfileLoader profileLoader;
	@Value("${llm.model:gpt-6-luna}")
	private String modelName;
	private static final Logger LOG = LoggerFactory.getLogger(BaseService.class);
	private static final AtomicLong REQUEST_ID_SEQUENCE = new AtomicLong();
	
	@PostConstruct
	public void setup() {
		baseUrl = setupProperties();
		LOG.debug("LLM API URL: {}", baseUrl);
	}
	

	public List<ChatCompletion> promptCompletion(Request2LLM req) {
		List<Question> qsts = req.question().split(req.batchSize());
		List<ChatCompletion> completions = new ArrayList<>();			
		
		for (Question q : qsts) {		
			ChatCompletion cc = request(q.toString());
			completions.add(cc);
		}	
		
		return completions;
	}
	
	public ChatCompletion promptCompletion(Question q) {
		return request(q.toString());
	}
	
	private ChatCompletion request(String userMessage) {
		long requestId = REQUEST_ID_SEQUENCE.incrementAndGet();
		LOG.debug("=== OpenAI API Request id={} ===", requestId);
		logRequestBody(requestId, "chat-completion", null, userMessage);
		ChatCompletionCreateParams params = ChatCompletionCreateParams.builder()
		        .addUserMessage(userMessage)
		        .model(ChatModel.of(modelName))
		        .build();
		
		ChatCompletion response = client.chat().completions().create(params);
		LOG.debug("=== OpenAI API Response id={} ===", requestId);
		LOG.debug("Model: {}", response.model());
		LOG.debug("Usage - Tokens: {}", response.usage());
		return response;
	}
	
	public List<CategorizationResponse> promptCategorization(Request2LLM req) {
		List<Question> qsts = req.question().split(req.batchSize());
		List<CategorizationResponse> catResponses = new ArrayList<>();		
		if (qsts.isEmpty()) {
			throw new IllegalArgumentException("No questions to process");
		}
		for (Question q : qsts) {
			catResponses = promptCategorization(q, catResponses);
		}
		LOG.debug("Total categorization responses: {}", catResponses.size());
		return catResponses;
	}
	
	public List<CategorizationResponse> promptCategorization(Question q, List<CategorizationResponse> catResponses) {
		LOG.debug("Requesting categorization for question batch");
		
		StructuredChatCompletion<CategorizationResponse> sCC = categorizationRequest(q.toString(false), q.getRowZeroSystemQuestionsString());
		sCC.choices().stream()
	        .flatMap(choice -> choice.message().content().stream())
	        .forEach(catResponses::add);
		
		return catResponses;
	}
	
	private StructuredChatCompletion<CategorizationResponse> categorizationRequest(String userMessage, String systemMessage) {
		long requestId = REQUEST_ID_SEQUENCE.incrementAndGet();
		LOG.debug("=== OpenAI Categorization Request id={} ===", requestId);
		LOG.debug("SystemMessage length: {}", systemMessage.length());
		LOG.debug("UserMessage length: {}", userMessage.length());
		
		String stableProfile = profileLoader == null ? "" : profileLoader.getProfile().promptInstructions();
		String combinedSystemMessage = stableProfile + "\n\n" + systemMessage;
		logRequestBody(requestId, "structured-categorization", combinedSystemMessage, userMessage);
		StructuredChatCompletionCreateParams<CategorizationResponse> params = ChatCompletionCreateParams.builder()
		        .addSystemMessage(combinedSystemMessage)
				.addUserMessage(userMessage)
		        .model(ChatModel.of(modelName))
		        .responseFormat(CategorizationResponse.class)
		        .build();
		
		StructuredChatCompletion<CategorizationResponse> response = client.chat().completions().create(params);
		LOG.debug("=== OpenAI Categorization Response id={} ===", requestId);
		logCacheUsage(requestId, response);
		LOG.debug("Choices count: {}", response.choices().size());
		if (!response.choices().isEmpty()) {
			var firstChoice = response.choices().get(0);
			LOG.debug("First choice has content: {}", firstChoice.message().content().isPresent());
			if (firstChoice.message().content().isPresent()) {
				var content = firstChoice.message().content().get();
				if (content instanceof CategorizationResponse catResp) {
					logCategorizationResponse(requestId, catResp);
				}
			}
		}
		return response;
	}

	private void logCacheUsage(long requestId, StructuredChatCompletion<?> response) {
		response.rawChatCompletion().usage().ifPresentOrElse(usage -> {
			long inputTokens = usage.promptTokens();
			long cachedTokens = usage.promptTokensDetails()
					.flatMap(details -> details.cachedTokens())
					.orElse(0L);
			double cachePercent = inputTokens == 0 ? 0.0 : cachedTokens * 100.0 / inputTokens;
			LOG.info("Prompt cache usage id={} inputTokens={} cachedTokens={} cachePercent={}%",
					requestId, inputTokens, cachedTokens, String.format(Locale.ROOT, "%.2f", cachePercent));
		}, () -> LOG.info("Prompt cache usage id={} unavailable (usage data missing)", requestId));
	}

	private void logRequestBody(long requestId, String requestType, String systemMessage, String userMessage) {
		if (!LOG.isDebugEnabled()) return;
		LOG.debug("Request body metadata id={} type={} model={}", requestId, requestType, modelName);
		if (systemMessage != null) {
			LOG.debug("Request body id={} system prompt: {}", requestId, visibleLineBreaks(systemMessage));
		}
		LOG.debug("Request body id={} user prompt: {}", requestId, visibleLineBreaks(userMessage));
	}

	private String visibleLineBreaks(String value) {
		int firstBreak = -1;
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\r' || c == '\n') {
				firstBreak = i;
				break;
			}
		}
		if (firstBreak < 0) return value;

		StringBuilder flattened = new StringBuilder(value.length());
		flattened.append(value, 0, firstBreak);
		for (int i = firstBreak; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\r' || c == '\n') {
				flattened.append(" \\n ");
				if (c == '\r' && i + 1 < value.length() && value.charAt(i + 1) == '\n') i++;
			} else {
				flattened.append(c);
			}
		}
		return flattened.toString();
	}

	private void logCategorizationResponse(long requestId, CategorizationResponse response) {
		if (!LOG.isDebugEnabled()) return;
		LOG.debug("=== Categorization Response id={} (tab-separated) ===", requestId);
		LOG.debug("commentId\tV1\tV1.1\tV1.2\tV2\tV2.1\tV3\tambiguous\treviewReason (<<...>>)\tjustification (<<...>>)\ttriggerSpans (<<...>>)");
		if (response.getComments() == null) {
			LOG.debug("<comments missing>");
			return;
		}

		for (CommentRow comment : response.getComments()) {
			if (comment == null) {
				LOG.debug("<null CommentRow>");
				continue;
			}
			Map<CategoryType, String> codes = new EnumMap<>(CategoryType.class);
			if (comment.getCategories() != null) {
				for (CategoryCol category : comment.getCategories()) {
					if (category != null && category.getEvaluationType() != null) {
						codes.put(category.getEvaluationType(), category.getCode());
					}
				}
			}

			LOG.debug("{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t<<{}>>\t<<{}>>\t<<{}>>",
					comment.getCommentId(),
					codes.getOrDefault(CategoryType.V1ALT, ""),
					codes.getOrDefault(CategoryType.V1_1ALT, ""),
					codes.getOrDefault(CategoryType.V1_2ALT, ""),
					codes.getOrDefault(CategoryType.V2ALT, ""),
					codes.getOrDefault(CategoryType.V2_1ALT, ""),
					codes.getOrDefault(CategoryType.V3ALT, ""),
					comment.isAmbiguous(),
					singleLine(comment.getReviewReason()),
					singleLine(comment.getJustification()),
					singleLine(comment.getTriggerSpans() == null ? "" : String.join(" | ", comment.getTriggerSpans())));
		}
	}

	private String singleLine(String value) {
		if (value == null || value.isEmpty()) return "";
		int firstControl = -1;
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\t' || c == '\r' || c == '\n') {
				firstControl = i;
				break;
			}
		}
		if (firstControl < 0) return value.trim();

		StringBuilder sanitized = new StringBuilder(value.length());
		sanitized.append(value, 0, firstControl);
		for (int i = firstControl; i < value.length(); i++) {
			char c = value.charAt(i);
			sanitized.append(c == '\t' || c == '\r' || c == '\n' ? ' ' : c);
		}
		return sanitized.toString().trim();
	}

	@Override
	public String getModelName() {
		return modelName;
	}
	
}
