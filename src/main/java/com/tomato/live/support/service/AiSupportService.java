package com.tomato.live.support.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProperties;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.security.UserPrincipal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

@Service
public class AiSupportService {

    private static final Logger log = LoggerFactory.getLogger(AiSupportService.class);

    private final SupportToolsService toolsService;
    private final CustomerRepository customerRepository;
    private final AppProperties.Ai aiProps;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AiSupportService(SupportToolsService toolsService,
                            CustomerRepository customerRepository,
                            AppProperties.Ai aiProps,
                            ObjectMapper objectMapper) {
        this.toolsService = toolsService;
        this.customerRepository = customerRepository;
        this.aiProps = aiProps;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(3, aiProps.timeoutSeconds())))
                .build();
    }

    public Map<String, Object> ask(UUID orderId, String question, UserPrincipal principal) {
        // Strict ownership check BEFORE any response, greeting, or AI tool execution
        Order order = toolsService.verifyOwnershipAndLoad(orderId, principal);

        // Conversational greetings return naturally without querying all order/Redis tools
        String greetingReply = matchGreeting(question);
        if (greetingReply != null) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("orderId", orderId.toString());
            res.put("answer", greetingReply);
            res.put("source", "greeting");
            res.put("delayCategory", null);
            res.put("data", Map.of());
            return res;
        }

        boolean isAdmin = principal.role().name().equals("ADMIN");
        UUID customerId = isAdmin
                ? order.getCustomerId()
                : customerRepository.findByUserId(principal.userId()).map(Customer::getId).orElse(null);

        Map<String, Object> details = toolsService.getOrderDetails(orderId, customerId, isAdmin);
        Map<String, Object> location = toolsService.getRiderLocation(orderId);
        Map<String, Object> eta = toolsService.calculateOrderETA(orderId);
        Map<String, Object> delay = toolsService.classifyDelayReason(orderId);

        if (aiProps.apiKey() != null && !aiProps.apiKey().isBlank()) {
            try {
                String llmAnswer = askOpenAiWithTools(orderId, customerId, isAdmin, question);
                if (llmAnswer != null && !llmAnswer.isBlank()) {
                    if (isGroundedAnswer(llmAnswer, details)) {
                        return buildResponse(orderId, llmAnswer, "openai", details, location, eta, delay, false);
                    }
                    log.warn("Rejected ungrounded LLM answer for order {} (contradicted DB status {}); falling back to verified template",
                            orderId, details.get("status"));
                    String fallbackAnswer = buildDeterministicAnswer(question, details, location, eta, delay);
                    return buildResponse(orderId, fallbackAnswer, "deterministic-db-fallback", details, location, eta, delay, true);
                }
            } catch (Exception ex) {
                log.warn("OpenAI provider unavailable, using deterministic DB fallback: {}", ex.getMessage());
            }
        }

        String fallbackAnswer = buildDeterministicAnswer(question, details, location, eta, delay);
        return buildResponse(orderId, fallbackAnswer, "deterministic-db-fallback", details, location, eta, delay, false);
    }

    /**
     * Rejects LLM replies that claim a conflicting terminal/lifecycle order status.
     */
    boolean isGroundedAnswer(String llmAnswer, Map<String, Object> verifiedDetails) {
        if (llmAnswer == null || llmAnswer.isBlank()) return false;
        String actualStatus = String.valueOf(verifiedDetails.get("status")).toUpperCase(Locale.ROOT);
        String upper = llmAnswer.toUpperCase(Locale.ROOT);
        for (OrderStatus candidate : OrderStatus.values()) {
            String name = candidate.name();
            if (!name.equals(actualStatus)) {
                // If LLM explicitly asserts "is <WRONG_STATUS>" or "status: <WRONG_STATUS>"
                if (upper.contains("IS " + name) || upper.contains("STATUS: " + name) || upper.contains("STATUS IS " + name)
                        || upper.contains("HAS BEEN " + name)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static String matchGreeting(String rawQuestion) {
        if (rawQuestion == null) return null;
        String q = rawQuestion.trim().toLowerCase(Locale.ROOT).replaceAll("[!?.,]+$", "").trim();
        if (q.matches("^(hi|hello|hey|hii|hlo|yo|namaste|good morning|good afternoon|good evening)$")) {
            return "Hello! Welcome to Tomato Live. How can I help you with orders, dispatch or delivery operations?";
        }
        if (q.matches("^(kaise ho|kese ho|kya haal hai|kya haal|how are you|how r u)$")) {
            return "Main badhiya hoon! Aapko order tracking ya operations mein kya help chahiye?";
        }
        if (q.matches("^(thanks|thank you|thx|shukriya|dhanyavaad)$")) {
            return "You're welcome! Let me know if you need anything else about your orders or deliveries.";
        }
        return null;
    }

    private String askOpenAiWithTools(UUID orderId, UUID customerId, boolean isAdmin, String question) throws Exception {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content",
                "You are Tomato Live customer support. ONLY answer using facts returned by the provided tools. " +
                        "Never invent order status, rider coordinates, payment status, or ETA. If a field is unavailable, state clearly that it is unavailable. " +
                        "Active orderId: " + orderId + "."));
        messages.add(Map.of("role", "user", "content", question));

        List<Map<String, Object>> tools = toolDefinitions();

        for (int turn = 0; turn < 3; turn++) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", aiProps.model() != null && !aiProps.model().isBlank() ? aiProps.model() : "gpt-4o-mini");
            payload.put("messages", messages);
            payload.put("tools", tools);
            payload.put("tool_choice", "auto");

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(aiProps.baseUrl() + "/chat/completions"))
                    .timeout(Duration.ofSeconds(Math.max(5, aiProps.timeoutSeconds())))
                    .header("Authorization", "Bearer " + aiProps.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new IllegalStateException("OpenAI HTTP " + resp.statusCode());
            }

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode messageNode = root.path("choices").path(0).path("message");
            JsonNode toolCalls = messageNode.path("tool_calls");

            if (toolCalls.isArray() && !toolCalls.isEmpty()) {
                messages.add(objectMapper.convertValue(messageNode, new TypeReference<>() {}));
                for (JsonNode call : toolCalls) {
                    String callId = call.path("id").asText();
                    String fnName = call.path("function").path("name").asText();
                    Map<String, Object> toolResult = executeTool(fnName, orderId, customerId, isAdmin);
                    messages.add(Map.of(
                            "role", "tool",
                            "tool_call_id", callId,
                            "content", objectMapper.writeValueAsString(toolResult)
                    ));
                }
            } else {
                return messageNode.path("content").asText(null);
            }
        }
        return null;
    }

    private Map<String, Object> executeTool(String fnName, UUID orderId, UUID customerId, boolean isAdmin) {
        return switch (fnName) {
            case "getOrderDetails" -> toolsService.getOrderDetails(orderId, customerId, isAdmin);
            case "getRiderLocation" -> toolsService.getRiderLocation(orderId);
            case "calculateOrderETA" -> toolsService.calculateOrderETA(orderId);
            case "classifyDelayReason" -> toolsService.classifyDelayReason(orderId);
            default -> Map.of("error", "Unknown tool: " + fnName);
        };
    }

    private List<Map<String, Object>> toolDefinitions() {
        return List.of(
                fnTool("getOrderDetails", "Retrieve verified order status, payment status, timestamps, and rider assignment."),
                fnTool("getRiderLocation", "Retrieve the assigned rider's latest real GPS coordinates from Redis GEO."),
                fnTool("calculateOrderETA", "Calculate delivery ETA from live rider coordinates and route distance."),
                fnTool("classifyDelayReason", "Classify any current delay reason using real dispatch and timing signals.")
        );
    }

    private Map<String, Object> fnTool(String name, String description) {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", name,
                        "description", description,
                        "parameters", Map.of(
                                "type", "object",
                                "properties", Map.of("orderId", Map.of("type", "string")),
                                "required", List.of("orderId")
                        )
                )
        );
    }

    private String buildDeterministicAnswer(String question,
                                            Map<String, Object> details,
                                            Map<String, Object> location,
                                            Map<String, Object> eta,
                                            Map<String, Object> delay) {
        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(details.get("orderId"))
                .append(" is currently ").append(details.get("status"))
                .append(" (payment: ").append(details.get("paymentStatus")).append("). ");

        if (Boolean.TRUE.equals(location.get("available"))) {
            sb.append("Your assigned rider was last seen at (")
                    .append(location.get("lat")).append(", ").append(location.get("lng"))
                    .append(") ").append(location.get("ageSeconds")).append(" seconds ago. ");
        } else {
            sb.append("Live rider GPS location is currently unavailable. ");
        }

        if (Boolean.TRUE.equals(eta.get("available"))) {
            sb.append("Estimated time to arrival is ").append(eta.get("etaMinutes")).append(" minute(s). ");
        } else {
            sb.append("ETA is currently unavailable. ");
        }

        String category = String.valueOf(delay.get("category"));
        if (!"UNKNOWN".equals(category)) {
            sb.append("Delay assessment [").append(category).append("]: ").append(delay.get("explanation"));
        }
        return sb.toString().trim();
    }

    private Map<String, Object> buildResponse(UUID orderId,
                                              String answer,
                                              String source,
                                              Map<String, Object> details,
                                              Map<String, Object> location,
                                              Map<String, Object> eta,
                                              Map<String, Object> delay,
                                              boolean validationFallback) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("orderId", orderId.toString());
        res.put("answer", answer);
        res.put("source", source);
        res.put("validationFallback", validationFallback);
        res.put("delayCategory", delay.get("category"));
        res.put("data", Map.of(
                "order", details,
                "riderLocation", location,
                "eta", eta,
                "delay", delay
        ));
        return res;
    }
}
