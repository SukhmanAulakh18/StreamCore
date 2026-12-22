# Deploy on AWS

[`deploy/terraform/aws/`](../../deploy/terraform/aws/README.md) holds the Terraform for one small environment: a single EC2 host reached over SSM Session Manager, an S3 bucket for backups and a monthly budget alert. The README there covers prerequisites, apply, connect, cost, destroy and what was checked.

**Not applied in a real AWS account.** The configuration is validated and scanned statically only. Installing the production stack on the host is to be completed by M9.2. For running locally, see [Run with Docker Compose](compose.md).
