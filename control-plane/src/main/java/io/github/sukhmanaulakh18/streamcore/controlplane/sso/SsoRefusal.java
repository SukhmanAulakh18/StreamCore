package io.github.sukhmanaulakh18.streamcore.controlplane.sso;

import java.util.Locale;

/** Why a single sign-on was refused. The lower-case name is the only thing the browser is told. */
public final class SsoRefusal extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Reason { FAILED, EMAIL_UNVERIFIED, DOMAIN_NOT_ALLOWED, ACCOUNT_EXISTS, IDENTITY_IN_USE, NOT_READY }

    private final Reason reason;

    public SsoRefusal(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }

    public String code() {
        return reason.name().toLowerCase(Locale.ROOT);
    }
}
