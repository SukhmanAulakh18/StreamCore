package io.github.sukhmanaulakh18.streamcore.controlplane.crypto;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.TotpRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.EnvelopeRow;
import io.github.sukhmanaulakh18.streamcore.controlplane.cluster.ClusterRepository.StoredCredentials;
import io.github.sukhmanaulakh18.streamcore.controlplane.db.WorkspaceTx;
import io.github.sukhmanaulakh18.streamcore.controlplane.webhook.WebhookRepository;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceRepository;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Startup check and key rotation over every stored envelope: each workspace's credentials and users' TOTP secrets. */
@Component
public class CredentialMaintenance {

    private static final Logger log = LoggerFactory.getLogger(CredentialMaintenance.class);

    private final Keyring keyring;
    private final CredentialCipher cipher;
    private final ClusterRepository clusters;
    private final WorkspaceRepository workspaces;
    private final WorkspaceTx tx;
    private final WebhookRepository webhooks;
    private final TotpRepository totp;

    public CredentialMaintenance(Keyring keyring, CredentialCipher cipher, ClusterRepository clusters,
            WorkspaceRepository workspaces, WorkspaceTx tx, WebhookRepository webhooks, TotpRepository totp) {
        this.totp = totp;
        this.webhooks = webhooks;
        this.keyring = keyring;
        this.cipher = cipher;
        this.clusters = clusters;
        this.workspaces = workspaces;
        this.tx = tx;
    }

    /** Refuses (throws) when stored credentials cannot be read with the configured keyring. */
    public void verifyKeyring() {
        Set<String> used = new LinkedHashSet<>();
        long count = 0;
        for (UUID ws : workspaces.allIds()) {
            List<EnvelopeRow> rows = new ArrayList<>(tx.inWorkspace(ws, () -> clusters.envelopes(ws)));
            rows.addAll(tx.inWorkspace(ws, () -> webhooks.envelopes(ws)));
            for (EnvelopeRow row : rows) {
                used.add(row.keyId());
                count++;
            }
        }
        for (EnvelopeRow row : totp.envelopes()) {
            used.add(row.keyId());
            count++;
        }
        if (count == 0) {
            return;
        }
        if (keyring.isEmpty()) {
            throw new CredentialCryptoException("Cluster credentials are stored but no keyring is configured."
                    + " Set STREAMCORE_KEYRING or STREAMCORE_KEYRING_FILE with the key(s) that encrypted them.");
        }
        for (String id : used) {
            if (!keyring.contains(id)) {
                throw new CredentialCryptoException("Cluster credentials were encrypted with key id '" + id
                        + "', which is not in the keyring (" + keyring.ids() + ")."
                        + " Add that key back, or re-enter the credentials. A streamcore.crypto.dev-key is regenerated"
                        + " on every start and cannot read credentials written by an earlier run.");
            }
        }
    }

    /** Re-wraps every data key under the primary key. The encrypted data is untouched. Returns the rows changed. */
    public int rewrapAll() {
        if (keyring.isEmpty()) {
            throw new CredentialCryptoException("Cannot re-wrap: no keyring is configured.");
        }
        int changed = 0;
        for (UUID ws : workspaces.allIds()) {
            List<EnvelopeRow> rows = tx.inWorkspace(ws, () -> clusters.envelopes(ws));
            for (EnvelopeRow row : rows) {
                if (row.keyId().equals(keyring.primaryId())) {
                    continue;
                }
                byte[] next = cipher.rewrap(row.ciphertext());
                StoredCredentials replacement = new StoredCredentials(next, cipher.keyId(next));
                boolean ok = tx.inWorkspace(ws, () -> clusters.replaceEnvelope(ws, row.id(), row.ciphertext(), replacement));
                if (ok) {
                    changed++;
                } else {
                    log.warn("Cluster {} changed while re-wrapping; run the re-wrap again", row.id());
                }
            }
            for (EnvelopeRow row : tx.inWorkspace(ws, () -> webhooks.envelopes(ws))) {
                if (row.keyId().equals(keyring.primaryId())) {
                    continue;
                }
                byte[] next = cipher.rewrap(row.ciphertext());
                StoredCredentials replacement = new StoredCredentials(next, cipher.keyId(next));
                if (tx.inWorkspace(ws, () -> webhooks.replaceEnvelope(ws, row.id(), row.ciphertext(), replacement))) {
                    changed++;
                } else {
                    log.warn("Webhook {} changed while re-wrapping; run the re-wrap again", row.id());
                }
            }
        }
        for (EnvelopeRow row : totp.envelopes()) {
            if (row.keyId().equals(keyring.primaryId())) {
                continue;
            }
            byte[] next = cipher.rewrap(row.ciphertext());
            StoredCredentials replacement = new StoredCredentials(next, cipher.keyId(next));
            if (tx.inTransaction(() -> totp.replaceEnvelope(row.id(), row.ciphertext(), replacement))) {
                changed++;
            } else {
                log.warn("The TOTP secret of user {} changed while re-wrapping; run the re-wrap again", row.id());
            }
        }
        log.info("Re-wrapped {} credential record(s) under key id {}", changed, keyring.primaryId());
        return changed;
    }
}
