package com.nivas.notification.sms;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;

/**
 * Exotel's SMS API, with the DLT entity and template ids sent per request
 * (DEC-13, tech-design §A5.2).
 *
 * <pre>
 * POST {base}/v1/Accounts/{sid}/Sms/send.json    Basic key:token
 * From, To, Body, DltEntityId, DltTemplateId, StatusCallback   (form)
 * </pre>
 *
 * <p>The vendor's field names live only in this class; they are confirmed in
 * the vendor sandbox at onboarding (a launch-day step) and the IT runs against
 * a stub server. Credentials are sent in the Authorization header only and are
 * never logged; errors carry the HTTP status, never the response body.
 */
public class ExotelSmsGateway implements SmsGateway {

    private final RestClient http;
    private final String path;
    private final String authorization;

    public ExotelSmsGateway(SmsProperties properties, RestClient.Builder builder) {
        if (blank(properties.accountSid()) || blank(properties.apiKey()) || blank(properties.apiToken())
                || blank(properties.senderId()) || blank(properties.dltEntityId())) {
            throw new IllegalStateException("NIVAS_SMS_PROVIDER=exotel needs NIVAS_SMS_ACCOUNT_SID, NIVAS_SMS_API_KEY, "
                    + "NIVAS_SMS_API_TOKEN, NIVAS_SMS_SENDER_ID and NIVAS_SMS_DLT_ENTITY_ID");
        }
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.connectTimeout());
        factory.setReadTimeout(properties.readTimeout());
        this.http = builder.clone().baseUrl(properties.baseUrl()).requestFactory(factory).build();
        this.path = "/v1/Accounts/" + properties.accountSid().trim() + "/Sms/send.json";
        this.authorization = "Basic " + Base64.getEncoder().encodeToString(
                (properties.apiKey().trim() + ":" + properties.apiToken().trim()).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public SmsResult send(SmsRequest request) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("From", request.senderId());
        form.add("To", request.toE164());
        form.add("Body", request.text());
        form.add("DltEntityId", request.dltEntityId());
        form.add("DltTemplateId", request.dltTemplateId());
        if (request.statusCallbackUrl() != null) {
            form.add("StatusCallback", request.statusCallbackUrl());
        }
        try {
            JsonNode body = http.post().uri(path)
                    .header(HttpHeaders.AUTHORIZATION, authorization)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(form)
                    .retrieve()
                    .body(JsonNode.class);
            JsonNode message = body == null ? null : body.path("SMSMessage");
            String sid = message == null || message.path("Sid").isMissingNode() ? null : message.path("Sid").asString();
            String status = message == null || message.path("Status").isMissingNode()
                    ? "submitted" : message.path("Status").asString();
            return new SmsResult(sid, status);
        } catch (HttpStatusCodeException ex) {
            int status = ex.getStatusCode().value();
            // 429 and 5xx may pass; any other 4xx is our request or our account.
            boolean retryable = status == 429 || status >= 500;
            throw new SmsGatewayException("SMS provider answered HTTP " + status, retryable, null);
        } catch (RestClientException ex) {
            // Connect or read timeout, connection refused, unreadable answer.
            throw new SmsGatewayException("SMS provider unreachable: " + ex.getClass().getSimpleName(), true, null);
        }
    }

    @Override
    public String name() {
        return SmsProperties.EXOTEL;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
