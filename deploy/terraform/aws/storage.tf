data "aws_caller_identity" "current" {}

locals {
  backup_prefix = "streamcore-backups/"
  anchor_prefix = "streamcore-anchors/"
}

resource "aws_s3_bucket" "backups" {
  #checkov:skip=CKV_AWS_18:No access logging; it needs a second bucket. CloudTrail data events can be enabled if access must be audited.
  #checkov:skip=CKV_AWS_144:No cross-region replication; doubles storage for a one-host environment.
  #checkov:skip=CKV_AWS_145:SSE-S3 by default; set backup_kms_key_arn to use a KMS key.
  #checkov:skip=CKV2_AWS_62:No event notifications; nothing consumes them.
  bucket = "${var.name}-backups-${data.aws_caller_identity.current.account_id}-${var.region}"

  # Not force_destroy: `terraform destroy` must not delete backups by accident.
}

resource "aws_s3_bucket_public_access_block" "backups" {
  bucket = aws_s3_bucket.backups.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "backups" {
  bucket = aws_s3_bucket.backups.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_versioning" "backups" {
  bucket = aws_s3_bucket.backups.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "backups" {
  bucket = aws_s3_bucket.backups.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = var.backup_kms_key_arn == null ? "AES256" : "aws:kms"
      kms_master_key_id = var.backup_kms_key_arn
    }
    bucket_key_enabled = var.backup_kms_key_arn != null
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "backups" {
  bucket = aws_s3_bucket.backups.id

  rule {
    id     = "expire-backups"
    status = "Enabled"

    filter {}

    expiration {
      days = var.backup_retention_days
    }

    noncurrent_version_expiration {
      noncurrent_days = var.backup_noncurrent_days
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }

  rule {
    id     = "remove-orphaned-delete-markers"
    status = "Enabled"

    filter {}

    expiration {
      expired_object_delete_marker = true
    }
  }

  depends_on = [aws_s3_bucket_versioning.backups]
}

data "aws_iam_policy_document" "backups_tls_only" {
  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.backups.arn, "${aws_s3_bucket.backups.arn}/*"]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "backups" {
  bucket = aws_s3_bucket.backups.id
  policy = data.aws_iam_policy_document.backups_tls_only.json

  depends_on = [aws_s3_bucket_public_access_block.backups]
}

# Audit-chain anchors (deploy/production/audit-anchor.sh). Its own bucket, because Object Lock in COMPLIANCE mode
# applies to every object: until an anchor's retention ends nobody, the account root included, can delete or
# overwrite that version, and the bucket cannot be emptied or destroyed.
resource "aws_s3_bucket" "anchors" {
  #checkov:skip=CKV_AWS_18:No access logging; it needs a second bucket. CloudTrail data events can be enabled if access must be audited.
  #checkov:skip=CKV_AWS_144:No cross-region replication; doubles storage for a one-host environment.
  #checkov:skip=CKV_AWS_145:SSE-S3 by default; set backup_kms_key_arn to use a KMS key.
  #checkov:skip=CKV2_AWS_62:No event notifications; nothing consumes them.
  bucket = "${var.name}-anchors-${data.aws_caller_identity.current.account_id}-${var.region}"

  object_lock_enabled = true
}

resource "aws_s3_bucket_public_access_block" "anchors" {
  bucket = aws_s3_bucket.anchors.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "anchors" {
  bucket = aws_s3_bucket.anchors.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_versioning" "anchors" {
  bucket = aws_s3_bucket.anchors.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_object_lock_configuration" "anchors" {
  bucket = aws_s3_bucket.anchors.id

  rule {
    default_retention {
      mode = "COMPLIANCE"
      days = var.anchor_retention_days
    }
  }

  depends_on = [aws_s3_bucket_versioning.anchors]
}

resource "aws_s3_bucket_server_side_encryption_configuration" "anchors" {
  bucket = aws_s3_bucket.anchors.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = var.backup_kms_key_arn == null ? "AES256" : "aws:kms"
      kms_master_key_id = var.backup_kms_key_arn
    }
    bucket_key_enabled = var.backup_kms_key_arn != null
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "anchors" {
  bucket = aws_s3_bucket.anchors.id

  rule {
    id     = "expire-anchors"
    status = "Enabled"

    filter {}

    # A day past the lock, so no version is still locked when it is due.
    expiration {
      days = var.anchor_retention_days + 1
    }

    noncurrent_version_expiration {
      noncurrent_days = 1
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }

  rule {
    id     = "remove-orphaned-delete-markers"
    status = "Enabled"

    filter {}

    expiration {
      expired_object_delete_marker = true
    }
  }

  depends_on = [aws_s3_bucket_versioning.anchors]
}

data "aws_iam_policy_document" "anchors_tls_only" {
  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.anchors.arn, "${aws_s3_bucket.anchors.arn}/*"]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "anchors" {
  bucket = aws_s3_bucket.anchors.id
  policy = data.aws_iam_policy_document.anchors_tls_only.json

  depends_on = [aws_s3_bucket_public_access_block.anchors]
}
