package io.github.sukhmanaulakh18.streamcore.controlplane.scim;

import java.util.UUID;

/** A request authenticated by a SCIM token: it acts on exactly one workspace and is nobody else. */
record ScimPrincipal(UUID workspaceId, UUID tokenId, String prefix) {}
