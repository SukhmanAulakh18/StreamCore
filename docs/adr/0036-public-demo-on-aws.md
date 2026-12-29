# ADR-0036: A public demo on AWS, deployed from CloudShell

Status: Accepted

## Context

The owner wants a public StreamCore with data in it without creating AWS keys or a domain. The AWS Terraform (ADR-0024) needs a domain name and creates a host with nothing installed, and no Kafka.

## Decision

- **One script in AWS CloudShell** (`deploy/terraform/aws/cloudshell-deploy.sh`) applies the Terraform with the console session's credentials and installs the stack through SSM Run Command. No AWS key leaves AWS.
- **Pinned to a tag or commit.** The script runs from a clone of the ref it deploys, and Terraform (version and SHA-256) and the images (by digest after the pull) are pinned. Without a release, `--build` builds on the host.
- **`domain_name` is optional.** Without it the site is `<a-b-c-d>.sslip.io` for the Elastic IP, a public DNS service that answers with the address in the name. The address is allocated before the instance and associated after it, so that first boot can be told the name.
- **The demo is an overlay** (`deploy/production/demo.compose.yaml`): a single-node Kafka on an internal network without published ports, and the demo producer. The production stack is otherwise unchanged, including the setup token.
- **The setup token is shown only to the operator.** The host encrypts it to a key that CloudShell makes for the run, so the SSM command history holds no usable token.
- **The demo producer is released** like the control plane: amd64 and arm64, build provenance and SBOM attestations.
- **State stays in CloudShell's home**, per region, with a copy the operator downloads. The script refuses to create a second host when the state is missing.

## Consequences

- Anyone can reach the sign-in page; only the holder of the token can create the first account (T-37).
- `sslip.io` is a third party. Whoever controls its DNS could point the name elsewhere and obtain a certificate for it, and certificate rate limits for the shared domain may be hit. A deployment that matters sets its own `domain_name`.
- The demo has one host, one broker and no backups. It is not a production setup.
- Nothing was applied in a real AWS account.
