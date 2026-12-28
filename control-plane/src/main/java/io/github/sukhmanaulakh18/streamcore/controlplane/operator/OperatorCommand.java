package io.github.sukhmanaulakh18.streamcore.controlplane.operator;

import io.github.sukhmanaulakh18.streamcore.controlplane.audit.AuditLog;
import io.github.sukhmanaulakh18.streamcore.controlplane.auth.OperatorActions;
import io.github.sukhmanaulakh18.streamcore.controlplane.observability.StreamcoreMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.PrintStream;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code java -jar app.jar operator ...}: account recovery, run on the host. It reads the same database settings as the
 * server, starts no web server, scheduler or migration, and exits.
 */
public final class OperatorCommand {

    static final String USAGE = """
            Usage:
              operator reset-second-factor EMAIL --by NAME
              operator reset-password-link EMAIL --by NAME [--url https://streamcore.example]
            NAME is who is doing this; it is written to the audit log. --url is the address people open the console at
            (default http://localhost:8080).""";

    private OperatorCommand() {}

    /** Runs one command and returns its exit code: 0 done, 1 refused or failed, 2 usage error. */
    public static int run(String[] args, PrintStream out, PrintStream err, String... springArgs) {
        List<String> words = new ArrayList<>();
        String by = null;
        String url = "http://localhost:8080";
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--by") && i + 1 < args.length) {
                by = args[++i].strip();
            } else if (args[i].equals("--url") && i + 1 < args.length) {
                url = args[++i];
            } else {
                words.add(args[i]);
            }
        }
        boolean known = words.size() == 2
                && (words.get(0).equals("reset-second-factor") || words.get(0).equals("reset-password-link"));
        if (!known || by == null || by.isEmpty() || by.length() > 100) {
            err.println(USAGE);
            return 2;
        }
        try (ConfigurableApplicationContext context = start(springArgs)) {
            OperatorActions actions = actions(context);
            if (words.get(0).equals("reset-second-factor")) {
                actions.resetSecondFactor(words.get(1), by);
                out.println("The second factor is off and the user's sessions have ended. They sign in with their password"
                        + " and can set up a new authenticator.");
            } else {
                out.println(actions.passwordResetLink(words.get(1), by, url));
                out.println("Valid for 30 minutes, once. Give it to that person only.");
            }
            return 0;
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 1;
        } catch (RuntimeException e) {
            err.println("The command failed: " + e.getClass().getSimpleName()
                    + ". Check the database settings and that the server has run its migrations.");
            return 1;
        }
    }

    private static ConfigurableApplicationContext start(String[] springArgs) {
        SpringApplication application = new SpringApplication(Context.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        // Quiet, so that the output is the answer; an argument or environment setting still wins.
        application.setDefaultProperties(Map.of("logging.level.root", "WARN"));
        return application.run(springArgs);
    }

    private static OperatorActions actions(ConfigurableApplicationContext context) {
        JdbcClient jdbc = context.getBean(JdbcClient.class);
        TransactionTemplate tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        AuditLog audit = new AuditLog(jdbc, context.getBean(JsonMapper.class), Clock.systemUTC(),
                new StreamcoreMetrics(new SimpleMeterRegistry()));
        return new OperatorActions(jdbc, tx, audit, Clock.systemUTC());
    }

    /** Only the database and JSON. Deliberately no {@code @Configuration}, so the server's component scan skips it. */
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
        JdbcClientAutoConfiguration.class, JdbcTemplateAutoConfiguration.class, JacksonAutoConfiguration.class})
    static class Context {}
}
