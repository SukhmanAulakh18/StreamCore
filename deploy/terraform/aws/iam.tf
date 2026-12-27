data "aws_iam_policy_document" "assume_ec2" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "host" {
  name_prefix        = "${var.name}-host-"
  assume_role_policy = data.aws_iam_policy_document.assume_ec2.json
}

# Session Manager access for operators.
resource "aws_iam_role_policy_attachment" "ssm" {
  role       = aws_iam_role.host.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

data "aws_iam_policy_document" "host" {
  statement {
    sid       = "ListBackupBucket"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.backups.arn]
  }

  # No delete actions: the host can add and read backups, not remove versions.
  statement {
    sid       = "ReadWriteBackups"
    actions   = ["s3:PutObject", "s3:GetObject"]
    resources = ["${aws_s3_bucket.backups.arn}/${local.backup_prefix}*"]
  }

  statement {
    sid       = "ListAnchorBucket"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.anchors.arn]
  }

  # No delete, retention or bucket configuration actions. Object Lock protects what is already written.
  statement {
    sid       = "AddAndReadAnchors"
    actions   = ["s3:PutObject", "s3:GetObject"]
    resources = ["${aws_s3_bucket.anchors.arn}/${local.anchor_prefix}*"]
  }

  dynamic "statement" {
    for_each = var.backup_kms_key_arn == null ? [] : [var.backup_kms_key_arn]

    content {
      sid       = "UseBackupKey"
      actions   = ["kms:GenerateDataKey", "kms:Decrypt"]
      resources = [statement.value]
    }
  }

  # AmazonSSMManagedInstanceCore allows reading every Parameter Store value in
  # the account. This host needs none of the account's own parameters.
  statement {
    sid           = "DenyOwnParameters"
    effect        = "Deny"
    actions       = ["ssm:GetParameter", "ssm:GetParameters"]
    not_resources = ["arn:aws:ssm:*:*:parameter/aws/*"]
  }
}

resource "aws_iam_role_policy" "host" {
  name   = "backups"
  role   = aws_iam_role.host.id
  policy = data.aws_iam_policy_document.host.json
}

resource "aws_iam_instance_profile" "host" {
  name_prefix = "${var.name}-host-"
  role        = aws_iam_role.host.name
}
