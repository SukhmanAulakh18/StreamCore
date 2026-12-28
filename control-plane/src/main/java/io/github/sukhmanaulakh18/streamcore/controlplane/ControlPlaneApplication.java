package io.github.sukhmanaulakh18.streamcore.controlplane;

import io.github.sukhmanaulakh18.streamcore.controlplane.operator.OperatorCommand;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ControlPlaneApplication {
    public static void main(String[] args) {
        // Account recovery from the host, without starting the server (docs/runbooks/lost-second-factor.md).
        if (args.length > 0 && args[0].equals("operator")) {
            System.exit(OperatorCommand.run(Arrays.copyOfRange(args, 1, args.length), System.out, System.err));
        }
        SpringApplication.run(ControlPlaneApplication.class, args);
    }
}
