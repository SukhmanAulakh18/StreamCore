package io.github.sukhmanaulakh18.streamcore.controlplane;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.HostResolver;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

/**
 * Webhook helpers. The resolver is a spy, so tests can point names that do not exist at any address. Each class closes its
 * context afterwards: cached contexts keep database connections, and PostgreSQL has only so many.
 */
@DirtiesContext
abstract class WebhookTestBase extends IntegrationTestBase {

    /** Resolves to a public address; nothing is ever sent there by these tests. */
    protected static final String PUBLIC = "public.test";
    protected static final String RECEIVER = "receiver.test";

    @MockitoSpyBean
    protected HostResolver resolver;

    @DynamicPropertySource
    static void webhookHosts(DynamicPropertyRegistry registry) {
        registry.add("streamcore.webhooks.allowed-hosts", () -> "localhost,127.0.0.1,public.test,receiver.test,rebind.test,10.0.0.5,192.168.1.1,169.254.169.254,100.100.100.200,[::1]");
    }

    /** The database is shared: a secret left behind would make a later test without a keyring refuse to start. */
    @AfterAll
    static void removeWebhooks() {
        OWNER.sql("truncate webhook_endpoints cascade").update();
    }

    @BeforeEach
    void names() throws UnknownHostException {
        resolves(PUBLIC, "93.184.216.34");
        resolves(RECEIVER, "127.0.0.1");
    }

    protected void resolves(String host, String... addresses) throws UnknownHostException {
        InetAddress[] found = new InetAddress[addresses.length];
        for (int i = 0; i < addresses.length; i++) {
            found[i] = InetAddress.getByName(addresses[i]);
        }
        doReturn(found).when(resolver).resolve(host);
    }

    protected static String webhooks(String slug) {
        return "/api/v1/workspaces/" + slug + "/webhooks";
    }

    protected static Map<String, Object> webhook(String url, String... events) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "hook");
        body.put("url", url);
        body.put("events", List.of(events.length == 0 ? new String[] {"replay.approval_needed"} : events));
        return body;
    }

    protected static Response create(Client c, String slug, Map<String, Object> body) {
        return c.post(webhooks(slug), JSON.writeValueAsString(body));
    }

    /** Creates a webhook and returns the response body. */
    protected static JsonNode created(Client c, String slug, Map<String, Object> body) {
        Response r = create(c, slug, body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    protected static String id(JsonNode created) {
        return created.get("webhook").get("id").asString();
    }

    protected static List<JsonNode> deliveries(Client c, String slug, String webhookId) {
        Response r = c.get(webhooks(slug) + "/" + webhookId + "/deliveries");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        List<JsonNode> out = new ArrayList<>();
        r.json().get("items").forEach(out::add);
        return out;
    }

    /** The stored payloads of one endpoint, oldest first. */
    protected static List<JsonNode> payloads(String slug, String webhookId) {
        return ownerTx(workspaceId(slug), j -> j.sql(
                        "select payload::text from webhook_deliveries where endpoint_id = :id order by created_at")
                .param("id", UUID.fromString(webhookId)).query(String.class).list())
                .stream().map(JSON::readTree).toList();
    }
}
