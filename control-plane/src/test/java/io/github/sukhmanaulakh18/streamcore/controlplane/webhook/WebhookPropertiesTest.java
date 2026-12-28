package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** application.yml maps the documented environment variable; Spring's relaxed binding alone would not. */
class WebhookPropertiesTest {

    @Test
    void theAllowlistComesFromItsOwnEnvironmentVariableAndIsEmptyWithoutIt() throws Exception {
        assertThat(hosts(Map.of("STREAMCORE_WEBHOOK_ALLOWED_HOSTS", "hooks.slack.com,*.example.com")))
                .containsExactly("hooks.slack.com", "*.example.com");
        assertThat(hosts(Map.of("STREAMCORE_ALLOWED_HOSTS", "broker.example.com"))).isEmpty();
    }

    private static List<String> hosts(Map<String, Object> variables) throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("variables", variables));
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        return Binder.get(environment).bindOrCreate("streamcore.webhooks", WebhookProperties.class).allowedHosts();
    }
}
