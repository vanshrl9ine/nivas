package com.nivas.notification.whatsapp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;

/**
 * Meta's WhatsApp Cloud API, template messages only (tech-design §A5.5):
 *
 * <pre>
 * POST {NIVAS_WHATSAPP_API_BASE}/{NIVAS_WHATSAPP_PHONE_NUMBER_ID}/messages   Bearer NIVAS_WHATSAPP_TOKEN
 * {"messaging_product":"whatsapp","to":"91…","type":"template",
 *  "template":{"name":…,"language":{"code":…},"components":[{"type":"body","parameters":[…]}]}}
 * → {"messages":[{"id":"wamid.…"}]}
 * </pre>
 *
 * <p>The token is sent in the Authorization header only and is never logged;
 * errors carry the HTTP status, never the response body.
 */
public class WhatsAppCloudClient {

    /** The API refused or failed; {@code retryable} when waiting could help (429, 5xx, no answer). */
    public static class WhatsAppApiException extends RuntimeException {

        private final boolean retryable;

        public WhatsAppApiException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    private final RestClient http;
    private final WhatsAppProperties properties;

    public WhatsAppCloudClient(WhatsAppProperties properties, RestClient.Builder builder) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.connectTimeout());
        factory.setReadTimeout(properties.readTimeout());
        this.http = builder.clone().baseUrl(properties.apiBaseOrDefault()).requestFactory(factory).build();
        this.properties = properties;
    }

    /** @return the message id WhatsApp gave the message ({@code wamid.…}), or null if it named none */
    public String sendTemplate(String toE164, String templateName, String language, List<String> bodyValues,
            String codeButtonValue) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("name", templateName);
        template.put("language", Map.of("code", language));
        List<Object> components = new ArrayList<>();
        if (!bodyValues.isEmpty()) {
            components.add(Map.of("type", "body", "parameters", bodyValues.stream()
                    .map(value -> Map.of("type", "text", "text", value)).toList()));
        }
        if (codeButtonValue != null) {
            components.add(Map.of("type", "button", "sub_type", "url", "index", "0",
                    "parameters", List.of(Map.of("type", "text", "text", codeButtonValue))));
        }
        template.put("components", components);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("recipient_type", "individual");
        body.put("to", toE164.startsWith("+") ? toE164.substring(1) : toE164);
        body.put("type", "template");
        body.put("template", template);
        try {
            JsonNode answer = http.post().uri("/{phoneNumberId}/messages", properties.phoneNumberId().strip())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.token().strip())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode id = answer == null ? null : answer.path("messages").path(0).path("id");
            return id == null || id.isMissingNode() || id.isNull() ? null : id.asString();
        } catch (HttpStatusCodeException ex) {
            int status = ex.getStatusCode().value();
            throw new WhatsAppApiException("WhatsApp answered HTTP " + status, status == 429 || status >= 500);
        } catch (RestClientException ex) {
            throw new WhatsAppApiException("WhatsApp did not answer: " + ex.getClass().getSimpleName(), true);
        }
    }
}
