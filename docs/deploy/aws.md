# Deploy on AWS

[`deploy/terraform/aws/`](../../deploy/terraform/aws/README.md) holds the Terraform for one small environment: a single EC2 host reached over SSM Session Manager, an S3 bucket for backups and a monthly budget alert. The README there covers prerequisites, apply, connect, cost, destroy and what was checked.

**Not applied in a real AWS account.** The configuration is validated and scanned statically only. To install the stack on the host, follow [the install runbook](../runbooks/install.md) ([what the stack is](production.md)). For running locally, see [Run with Docker Compose](compose.md).

## Public demo

To put a demo with its own Kafka online from AWS CloudShell, without a domain, follow [Public demo on AWS](../runbooks/public-demo.md).
