locals {
  # sslip.io resolves a-b-c-d.sslip.io to a.b.c.d, so no DNS record is needed (ADR-0036).
  site_name = var.domain_name != null ? var.domain_name : "${replace(aws_eip.host.public_ip, ".", "-")}.sslip.io"
}

# Latest Amazon Linux 2023 arm64 AMI, published by AWS as a public SSM parameter.
data "aws_ssm_parameter" "al2023" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

resource "aws_instance" "host" {
  #checkov:skip=CKV_AWS_88:The single host serves HTTPS itself; there is no load balancer or NAT in this environment.
  #checkov:skip=CKV_AWS_126:Detailed (1 minute) monitoring is billed extra and nothing here alarms on it.
  ami                    = data.aws_ssm_parameter.al2023.insecure_value
  instance_type          = var.instance_type
  subnet_id              = aws_subnet.public.id
  vpc_security_group_ids = [aws_security_group.host.id]
  iam_instance_profile   = aws_iam_instance_profile.host.name
  ebs_optimized          = true

  # Needed so that first boot can install packages before the Elastic IP is
  # attached; the Elastic IP then replaces this address.
  associate_public_ip_address = true

  # No key_name: there is no SSH access.

  metadata_options {
    http_endpoint = "enabled"
    http_tokens   = "required"
    # A hop limit of 1 keeps containers on a bridge network from reading the
    # instance role credentials.
    http_put_response_hop_limit = 1
  }

  root_block_device {
    volume_type = "gp3"
    volume_size = var.root_volume_gb
    encrypted   = true
  }

  user_data = templatefile("${path.module}/user_data.sh.tftpl", {
    domain_name   = local.site_name
    region        = var.region
    backup_bucket = aws_s3_bucket.backups.bucket
    backup_prefix = local.backup_prefix
    anchor_bucket = aws_s3_bucket.anchors.bucket
    anchor_prefix = local.anchor_prefix
    demo          = var.demo
  })

  tags = { Name = var.name }

  lifecycle {
    # A newer AMI must not replace the host, because the root volume holds the
    # database. Replace it on purpose with `terraform apply -replace=...`.
    ignore_changes = [ami]
  }

  # First boot needs the route to the internet and the role to exist.
  depends_on = [
    aws_route_table_association.public,
    aws_vpc_security_group_egress_rule.all,
    aws_iam_role_policy_attachment.ssm,
    aws_iam_role_policy.host,
  ]
}

# The address comes first and is associated afterwards: the instance's user data names the site, which may be derived
# from the address, so the address must not depend on the instance.
resource "aws_eip" "host" {
  domain = "vpc"

  tags = { Name = var.name }

  depends_on = [aws_internet_gateway.this]
}

resource "aws_eip_association" "host" {
  instance_id   = aws_instance.host.id
  allocation_id = aws_eip.host.id
}
