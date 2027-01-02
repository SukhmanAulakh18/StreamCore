# Run StreamCore in GitHub Codespaces

A codespace is a cloud machine that GitHub runs for you. GitHub accounts get a monthly allowance of free Codespaces use, without a payment card (current limits: [GitHub's billing page](https://docs.github.com/billing/managing-billing-for-your-products/managing-billing-for-github-codespaces/about-billing-for-github-codespaces)). The repository's `.devcontainer/` starts the published release images in one, with Kafka, PostgreSQL and the demo producer, and nothing to type.

It is for trying StreamCore and showing it to people, not for an always-on site:

- A codespace stops after about 30 minutes without activity (the default; you can change it in your GitHub settings), and the site is down until you start it again. Your data stays in the codespace until you delete it.
- Every running hour counts against the free allowance. Stop the codespace when you are done (Codespaces page, `...`, Stop codespace).
- The address belongs to the codespace and changes if you make a new one.

For an always-on site, see the [public demo on AWS](../runbooks/public-demo.md).

## Start it

1. On the repository page, click **Code**, then the **Codespaces** tab, then **Create codespace on main**.
2. Wait a few minutes. On first start, `.devcontainer/setup.sh` makes this codespace's own encryption key and a one-time setup token in `.devcontainer/.env` (ignored by Git). `.devcontainer/start.sh` then pulls the images and starts the stack. It runs again each time the codespace starts.
3. The terminal prints the console address, `https://<codespace>-8080.app.github.dev`, and the setup token. If you closed it, run `bash .devcontainer/start.sh` again: it prints both and leaves the running stack as it is.
4. Open the address and register. The first account must give the setup token and becomes the owner of the workspace `local`. Later accounts need an invitation.

## Update it

An existing codespace keeps the images it started with. To move it to a newer release, run in its terminal:

```sh
git pull
bash .devcontainer/start.sh
```

Your account, workspace and data stay: they are in the codespace's Postgres volume.

## Passkeys

`start.sh` sets the passkey address to this codespace's forwarded address, so passkeys work here (Account, Second
factor, after turning on an authenticator app code). A passkey made in one codespace does not work in another, because
each has its own address ([second factor](../auth/mfa.md)).

## Share it

The address is private at first: only your GitHub account can open it. To let others see it, open the **Ports** tab, right-click port 8080, and choose **Port Visibility**, then **Public**. Register the owner account before you do this. Until then, the setup token is what stops someone else from taking the workspace.

Anyone with a public address can reach the sign-in page. Give people accounts by invitation, and set the port back to **Private** when you are done showing it.

## What is different from the local quick start

| | Local quick start | Codespaces |
|---|---|---|
| Images | built from source | the release images by digest (`.devcontainer/compose.codespaces.yaml`) |
| Encryption key | the public example key | a key made for this codespace |
| First account | anyone who reaches it | needs the setup token |
| Cookies | not `Secure` (plain HTTP) | `Secure` (the address is HTTPS) |

Cluster passwords you enter are encrypted with the codespace's key in `.devcontainer/.env`. Deleting the codespace deletes both.
