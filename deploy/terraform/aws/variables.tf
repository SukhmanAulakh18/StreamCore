variable "region" {
  description = "AWS region for every resource, for example us-east-1."
  type        = string

  validation {
    condition     = can(regex("^[a-z]{2}(-[a-z]+)+-[0-9]$", var.region))
    error_message = "region must look like an AWS region name, for example us-east-1."
  }
}

variable "name" {
  description = "Name prefix for resources. Also part of the backup bucket name."
  type        = string
  default     = "streamcore"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,18}[a-z0-9]$", var.name))
    error_message = "name must be 3 to 20 lowercase letters, digits or hyphens, starting with a letter and not ending with a hyphen."
  }
}

variable "instance_type" {
  description = "EC2 instance type. Graviton (arm64) only, because the AMI is the arm64 Amazon Linux 2023 image."
  type        = string
  default     = "t4g.small"

  validation {
    condition     = can(regex("^[a-z]+[0-9]+g[a-z-]*\\.[a-z0-9-]+$", var.instance_type))
    error_message = "instance_type must be a Graviton type such as t4g.small or m7g.large."
  }
}

variable "demo" {
  description = "Prepare the host for the public demo (a Kafka broker and a producer next to the stack) with a 2 GiB swap file on first boot. The default instance_type is enough for it; deploy/production/demo.compose.yaml starts the demo."
  type        = bool
  default     = false
}

variable "root_volume_gb" {
  description = "Size of the encrypted gp3 root volume in GiB. It holds the OS, images and the database."
  type        = number
  default     = 20

  validation {
    condition     = var.root_volume_gb >= 8 && var.root_volume_gb <= 16384 && floor(var.root_volume_gb) == var.root_volume_gb
    error_message = "root_volume_gb must be a whole number from 8 to 16384."
  }
}

variable "domain_name" {
  description = "DNS name that Caddy serves over HTTPS. Terraform does not create the record: point it at the Elastic IP yourself. Null uses <Elastic IP with hyphens>.sslip.io, a third-party DNS name that needs no record."
  type        = string
  default     = null

  validation {
    condition     = var.domain_name == null || can(regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$", var.domain_name))
    error_message = "domain_name must be a lowercase fully qualified name, for example streamcore.example.com."
  }
}

variable "budget_monthly_usd" {
  description = "Monthly cost budget in USD for the whole AWS account. It alerts; it does not stop spending."
  type        = number

  validation {
    condition     = var.budget_monthly_usd > 0
    error_message = "budget_monthly_usd must be greater than 0."
  }
}

variable "budget_alert_emails" {
  description = "Email addresses that receive budget alerts (1 to 10)."
  type        = list(string)

  validation {
    condition = (
      length(var.budget_alert_emails) >= 1 &&
      length(var.budget_alert_emails) <= 10 &&
      alltrue([for e in var.budget_alert_emails : can(regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", e))])
    )
    error_message = "budget_alert_emails needs 1 to 10 valid email addresses."
  }
}

variable "backup_retention_days" {
  description = "Days before a backup object expires (it then becomes a noncurrent version)."
  type        = number
  default     = 30

  validation {
    condition     = var.backup_retention_days >= 1 && floor(var.backup_retention_days) == var.backup_retention_days
    error_message = "backup_retention_days must be a whole number, 1 or more."
  }
}

variable "backup_noncurrent_days" {
  description = "Days an expired or overwritten backup version is kept before it is deleted for good."
  type        = number
  default     = 30

  validation {
    condition     = var.backup_noncurrent_days >= 1 && floor(var.backup_noncurrent_days) == var.backup_noncurrent_days
    error_message = "backup_noncurrent_days must be a whole number, 1 or more."
  }
}

variable "backup_kms_key_arn" {
  description = "Optional KMS key ARN for backup bucket encryption. Null uses SSE-S3 (AES256)."
  type        = string
  default     = null

  validation {
    condition     = var.backup_kms_key_arn == null || can(regex("^arn:aws[a-z-]*:kms:[a-z0-9-]+:[0-9]{12}:key/.+$", var.backup_kms_key_arn))
    error_message = "backup_kms_key_arn must be a KMS key ARN (not an alias), or null."
  }
}

variable "anchor_retention_days" {
  description = "Object Lock (COMPLIANCE) retention of audit anchors. Nobody can delete an anchor or shorten its retention before this ends."
  type        = number
  default     = 400

  validation {
    condition     = var.anchor_retention_days >= 1 && floor(var.anchor_retention_days) == var.anchor_retention_days
    error_message = "anchor_retention_days must be a whole number of at least 1."
  }
}

variable "allowed_ingress_cidrs" {
  description = "IPv4 CIDR blocks that may reach ports 80 and 443. Automatic certificates need the certificate authority to reach the host."
  type        = list(string)
  default     = ["0.0.0.0/0"]

  validation {
    condition = (
      length(var.allowed_ingress_cidrs) > 0 &&
      alltrue([for c in var.allowed_ingress_cidrs : can(cidrnetmask(c))])
    )
    error_message = "allowed_ingress_cidrs needs at least one IPv4 CIDR block, for example 203.0.113.0/24."
  }
}

variable "tags" {
  description = "Extra tags added to every resource."
  type        = map(string)
  default     = {}
}
