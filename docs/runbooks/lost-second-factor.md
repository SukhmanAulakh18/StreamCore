# A user lost their authenticator

Come here when someone cannot sign in because the authenticator is gone and they have no recovery code. With a recovery code they need no help: sign in with it, then replace the factor on the Account page ([second factor](../auth/mfa.md)).

1. Confirm that the request comes from that person, by a channel an attacker with their password would not control. The reset removes the only thing that stops such an attacker.
2. On the host, in the Compose project directory:

   ```sh
   docker compose run --rm --no-deps app operator reset-second-factor ada@example.com --by "Your Name"
   ```

   The local demo stack calls the service `control-plane` instead of `app`. Exit code 0 means done; 1 means nothing was changed (no such account, or no second factor).
3. Ask them to sign in and set up a new authenticator. A workspace that requires a second factor sends them there.
4. If the password may be known to someone else, also send a [password reset link](../auth/mfa.md#password-reset).

The reset ends the user's sessions and is in the audit log as `auth.second_factor_reset` with the name given to `--by`.

Not exercised: the command was run from the application jar against a test database, not through `docker compose run` on either stack.
