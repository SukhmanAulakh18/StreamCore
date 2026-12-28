package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.springframework.stereotype.Component;

/** Name resolution for webhook targets. A bean so that tests can answer for names that do not exist. */
@Component
public class HostResolver {

    public InetAddress[] resolve(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }
}
