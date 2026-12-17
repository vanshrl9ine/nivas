package com.nivas.notification.email;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;
import com.nivas.notification.NotificationChannel;
import com.nivas.notification.template.NotificationCategory;
import com.nivas.notification.template.RenderedMessage;
import com.nivas.notification.template.TemplateRegistry;
import com.samskivert.mustache.Escapers;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;

/**
 * Turns a notification into an email (tech-design A5.1, §3.17.3): the
 * registry's subject and text, inside a shared layout with the logo, the
 * postal address, the grievance and safety links; multipart HTML and text.
 *
 * <p>Content comes from {@code templates/email/{templateId}.html|txt.mustache}
 * when there is one, else from {@code _generic} with the registry text. HTML is
 * escaped by JMustache. Every link is absolute on {@code NIVAS_SITE_URL} and
 * carries only {@code utm_source}, {@code utm_medium=email} and
 * {@code utm_campaign}; listing links are {@code /properties/{ref}} (DEC-16).
 * There is no tracking pixel and no per-recipient image URL.
 */
@Component
public class EmailRenderer {

    static final String DIR = "templates/email/";
    static final String ALERT_ONE_CLICK = "/api/v1/saved-searches/unsubscribe/one-click?t=";
    static final String PREFERENCES_ONE_CLICK = "/api/v1/notifications/preferences/unsubscribe?t=";
    static final String ONE_CLICK = "List-Unsubscribe=One-Click";
    /** The web's brand mark (public/brand/logo-512.png). */
    static final String LOGO_PATH = "/brand/logo-512.png";

    private final TemplateRegistry registry;
    private final EmailProperties properties;
    private final SignedTokens tokens;
    /** HTML escaping of the five significant characters only ("=" stays readable in links). */
    private static final Mustache.Escaper HTML_ESCAPER = Escapers.simple(new String[][] {
            { "&", "&amp;" }, { "<", "&lt;" }, { ">", "&gt;" }, { "\"", "&quot;" }, { "'", "&#39;" } });

    private final Mustache.Compiler html = Mustache.compiler().defaultValue("").emptyStringIsFalse(true)
            .withEscaper(HTML_ESCAPER);
    private final Mustache.Compiler text = Mustache.compiler().defaultValue("").emptyStringIsFalse(true).escapeHTML(false);
    private final Map<String, Optional<Template>> compiled = new ConcurrentHashMap<>();
    /** Listing cards one email shows at most (F-17). */
    static final int MAX_HOMES = 6;

    public EmailRenderer(TemplateRegistry registry, EmailProperties properties, SignedTokens tokens) {
        this.registry = registry;
        this.properties = properties;
        this.tokens = tokens;
    }

    /**
     * @param recipientId the account it goes to, when known (category unsubscribe needs it)
     */
    public EmailContent render(UUID deliveryId, String templateId, UUID recipientId, Map<String, String> params) {
        // PM-SELLER-06: the receipt's rupee amount and invoice wording, for the layout too.
        Map<String, String> values = new HashMap<>(TemplateRegistry.derived(templateId,
                params == null ? Map.of() : params));
        String campaign = templateId == null ? "notification" : templateId.replaceAll("[^A-Za-z0-9]+", "_");
        // The registry text names {{url}}: make it absolute before it is used anywhere.
        String link = absolute(values.get("url"), campaign);
        if (link != null) {
            values.put("url", link);
        } else {
            values.remove("url");
        }
        RenderedMessage message = registry.render(templateId, values, NotificationChannel.IN_APP);
        NotificationCategory category = TemplateRegistry.category(templateId);

        Map<String, Object> model = new HashMap<>();
        model.put("subject", message.title());
        model.put("body", message.body());
        model.put("params", values);
        model.put("cta", cta(templateId, values, campaign, link));
        model.put("listing", listing(values, campaign));
        List<Map<String, String>> homes = homes(values, campaign);
        model.put("homes", homes.isEmpty() ? null : homes);
        model.put("sponsored", homes.isEmpty() ? null : sponsored(values));
        String searchUrl = absolute(values.get("searchUrl"), campaign);
        if (searchUrl != null) {
            String total = values.get("totalCount");
            model.put("seeAll", Map.of("url", searchUrl,
                    "label", total == null || total.isBlank() ? "See all matches" : "See all " + total + " matches"));
        }
        String manageUrl = absolute(values.get("manageUrl"), campaign);
        if (manageUrl != null) {
            model.put("manageUrl", manageUrl);
        }
        Map<String, String> site = new LinkedHashMap<>();
        site.put("url", properties.site() + "/?" + utm(campaign));
        // The web's square brand mark (review B3-W2-3: there is no /logo.png); the name is text beside it.
        site.put("logoUrl", properties.site() + LOGO_PATH);
        site.put("safetyUrl", properties.site() + "/safety?" + utm(campaign));
        site.put("grievanceUrl", properties.site() + "/grievance?" + utm(campaign));
        site.put("postalAddress", properties.postalAddress() == null ? "" : properties.postalAddress().strip());
        model.put("site", site);

        Map<String, String> headers = new LinkedHashMap<>();
        unsubscribe(category, recipientId, values, campaign, model, headers);

        String htmlContent = template(templateId, "html").execute(model);
        String textContent = template(templateId, "txt").execute(model);
        model.put("content", htmlContent);
        String htmlBody = layout("html").execute(model);
        model.put("content", textContent);
        String textBody = layout("txt").execute(model);
        return new EmailContent(message.title(), htmlBody, textBody, headers);
    }

    private void unsubscribe(NotificationCategory category, UUID recipientId, Map<String, String> values,
            String campaign, Map<String, Object> model, Map<String, String> headers) {
        if (!category.unsubscribable()) {
            return;
        }
        String mailto = "<mailto:unsubscribe@" + properties.fromDomain() + "?subject=unsubscribe>";
        String api = properties.api();
        String oneClick = null;
        if (category == NotificationCategory.ALERTS) {
            String token = values.get("unsubscribeToken");
            if (token != null && !token.isBlank()) {
                String t = URLEncoder.encode(token.strip(), StandardCharsets.UTF_8);
                // The visible link opens the web page, which POSTs (DEC-16: no state change on GET).
                model.put("unsubscribeUrl", properties.site() + "/alerts/unsubscribe?t=" + t + "&" + utm(campaign));
                oneClick = api == null ? null : api + ALERT_ONE_CLICK + t;
            }
        } else if (recipientId != null) {
            String t = tokens.sign(SignedTokens.UNSUBSCRIBE, Map.of("c", category.name(), "r", recipientId.toString()),
                    SignedTokens.UNSUBSCRIBE_TTL);
            oneClick = api == null ? null : api + PREFERENCES_ONE_CLICK + t;
            // BE3-17: the web page offers "stop these emails" for this category and POSTs (DEC-16).
            model.put("preferencesUrl", properties.site() + "/account/email-preferences?t="
                    + URLEncoder.encode(t, StandardCharsets.UTF_8) + "&" + utm(campaign));
        }
        // Review B3-W2-3: the web has no /account/notifications; signed-in choices live on /account.
        model.putIfAbsent("preferencesUrl", properties.site() + "/account?" + utm(campaign));
        headers.put("List-Unsubscribe", oneClick == null ? mailto : "<" + oneClick + ">, " + mailto);
        if (oneClick != null) {
            headers.put("List-Unsubscribe-Post", ONE_CLICK);
        }
    }

    private Map<String, String> cta(String templateId, Map<String, String> values, String campaign, String link) {
        String url = link;
        if (url == null && values.get("ref") != null) {
            url = listingUrl(values.get("ref"), campaign);
        }
        if (url == null) {
            return null;
        }
        return Map.of("url", url, "label", ctaLabel(templateId));
    }

    private Map<String, String> listing(Map<String, String> values, String campaign) {
        String ref = values.get("ref");
        if (ref == null || ref.isBlank()) {
            return null;
        }
        Map<String, String> listing = new HashMap<>();
        listing.put("url", listingUrl(ref, campaign));
        listing.put("title", values.getOrDefault("listingTitle", "View the home"));
        String image = values.get("coverImageUrl");
        // Listing photos only, over https; never a per-recipient URL.
        if (image != null && image.startsWith("https://") && !image.contains("?")) {
            listing.put("imageUrl", image);
        }
        return listing;
    }

    /**
     * Listing cards from {@code homes.<i>.*} parameters (a saved-search alert
     * names up to six). A card without a {@code ref} has no link; an image
     * that is not a plain https listing photo is dropped (T-06).
     */
    List<Map<String, String>> homes(Map<String, String> values, String campaign) {
        List<Map<String, String>> homes = new ArrayList<>();
        for (int i = 0; i < MAX_HOMES; i++) {
            String prefix = "homes." + i + ".";
            String title = values.get(prefix + "title");
            String ref = values.get(prefix + "ref");
            if (title == null && ref == null) {
                break;
            }
            Map<String, String> home = new HashMap<>();
            home.put("title", title == null ? "View the home" : title);
            if (ref != null && !ref.isBlank()) {
                home.put("url", listingUrl(ref, campaign));
            }
            for (String field : List.of("price", "bedrooms", "locality", "badge")) {
                String value = values.get(prefix + field);
                if (value != null && !value.isBlank()) {
                    home.put(field, value);
                }
            }
            String image = values.get(prefix + "imageUrl");
            if (image != null && image.startsWith("https://") && !image.contains("?") && home.containsKey("url")) {
                home.put("imageUrl", image);
            }
            homes.add(home);
        }
        return homes;
    }

    /**
     * The alert's sponsored home (BE3-11, F-07): one card after the matched
     * homes, labelled "Promoted", linking to {@code /r/{emailToken}} so the
     * click is counted and redirected by the web. Null when the alert has none.
     */
    Map<String, String> sponsored(Map<String, String> values) {
        String token = values.get("promotion.emailToken");
        String title = values.get("promotion.title");
        if (token == null || token.isBlank() || title == null || title.isBlank()
                || values.get("promotion.placementId") == null) {
            return null;
        }
        Map<String, String> card = new HashMap<>();
        card.put("label", "Promoted");
        card.put("title", title);
        card.put("url", properties.site() + "/r/" + URLEncoder.encode(token.strip(), StandardCharsets.UTF_8));
        String price = values.get("promotion.priceText");
        if (price != null && !price.isBlank()) {
            card.put("price", price);
        }
        String bedrooms = values.get("promotion.bedrooms");
        if (bedrooms != null && !bedrooms.isBlank()) {
            card.put("bedrooms", bedrooms + " BHK");
        }
        String locality = values.get("promotion.localityName");
        String city = values.get("promotion.city");
        if (locality != null && city != null) {
            card.put("locality", locality + ", " + city);
        } else if (locality != null || city != null) {
            card.put("locality", locality != null ? locality : city);
        }
        String image = values.get("promotion.coverImageUrl");
        if (image != null && image.startsWith("https://") && !image.contains("?")) {
            card.put("imageUrl", image);
        }
        return card;
    }

    String listingUrl(String ref, String campaign) {
        return properties.site() + "/properties/" + URLEncoder.encode(ref.strip(), StandardCharsets.UTF_8) + "?"
                + utm(campaign);
    }

    /** A site path made absolute with the UTMs; anything else (another host, a scheme) is dropped. */
    String absolute(String path, String campaign) {
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            return null;
        }
        return properties.site() + path + (path.contains("?") ? "&" : "?") + utm(campaign);
    }

    static String utm(String campaign) {
        return "utm_source=nivas&utm_medium=email&utm_campaign=" + campaign;
    }

    static String ctaLabel(String templateId) {
        String id = templateId == null ? "" : templateId.toLowerCase(Locale.ROOT);
        if (id.startsWith("auth.password_reset")) {
            return "Choose a new password";
        }
        if (id.equals("auth.email_verify")) {
            return "Confirm my email";
        }
        if (id.startsWith("lead.new") || id.startsWith("lead.contact_revealed") || id.startsWith("lead.follow")) {
            return "Open your leads";
        }
        if (id.startsWith("saved_search") || id.startsWith("saved-search")) {
            return "Manage alerts";
        }
        if (id.startsWith("billing.")) {
            return "View your orders";
        }
        return "Open Nivas";
    }

    private Template template(String templateId, String kind) {
        String id = templateId == null ? "" : templateId.replace("saved-search.alert", "saved_search.alert");
        return load(id + "." + kind).or(() -> load("_generic." + kind)).orElseThrow();
    }

    private Template layout(String kind) {
        return load("_layout." + kind).orElseThrow();
    }

    private Optional<Template> load(String name) {
        return compiled.computeIfAbsent(name, key -> {
            ClassPathResource resource = new ClassPathResource(DIR + key + ".mustache");
            if (!resource.exists()) {
                return Optional.empty();
            }
            try (Reader reader = new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8)) {
                return Optional.of((key.endsWith(".html") ? html : text).compile(reader));
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
    }
}
