#!/usr/bin/env bash
# Puts a public StreamCore demo on AWS, run from AWS CloudShell (docs/runbooks/public-demo.md, ADR-0036).
# Run it from a clone of the tag being deployed; see --help. Safe to run again.
set -euo pipefail

terraform_version=1.17.3
terraform_sha256_amd64=c020da3e2b9e6ab1484119034bfe4233aa2b1669fc10e2455edded020ccd0510
terraform_sha256_arm64=f776c79bfd8ab9c2ddef36a2a2c27b8b44f9cd0ab56f7e6ce1e39e5884a985db
repository=https://github.com/SukhmanAulakh18/StreamCore.git

usage() {
  cat <<'USAGE'
usage: cloudshell-deploy.sh --release vX.Y.Z --email ADDRESS [options]
       cloudshell-deploy.sh --build --ref COMMIT --email ADDRESS [options]
       cloudshell-deploy.sh --destroy [--region REGION]

  --release vX.Y.Z   deploy the images published for this release tag
  --build            build the images on the host instead (with --release, or with --ref)
  --ref COMMIT       a full 40-character commit ID or a release tag; only with --build
  --email ADDRESS    receives the budget alerts (kept for later runs)
  --region REGION    AWS region (default us-east-1)
  --budget USD       monthly budget that alerts, for the whole account (default 30)
  --instance-type T  Graviton instance type (default t4g.small; t4g.medium with --build)
  --yes              do not ask before Terraform changes anything
  --destroy          delete everything this script created, including the database
  -h, --help         this text
USAGE
}

die() {
  echo "error: $*" >&2
  exit 1
}
bad_usage() {
  echo "error: $*" >&2
  usage >&2
  exit 2
}

release='' ref='' email='' region=us-east-1 budget=30 instance_type='' build=0 destroy=0 yes=0
while (($#)); do
  case $1 in
    --release | --ref | --email | --region | --budget | --instance-type)
      (($# >= 2)) && [[ -n $2 ]] || bad_usage "$1 needs a value"
      case $1 in
        --release) release=$2 ;;
        --ref) ref=$2 ;;
        --email) email=$2 ;;
        --region) region=$2 ;;
        --budget) budget=$2 ;;
        --instance-type) instance_type=$2 ;;
      esac
      shift 2
      ;;
    --build) build=1 && shift ;;
    --destroy) destroy=1 && shift ;;
    --yes) yes=1 && shift ;;
    -h | --help)
      usage
      exit 0
      ;;
    *) bad_usage "unknown argument: $1" ;;
  esac
done

tag_pattern='^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$'
[[ $region =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] || bad_usage "--region does not look like an AWS region"
work=${HOME:?}/.streamcore-demo/$region
if ((!destroy)); then
  [[ -z $release || $release =~ $tag_pattern ]] || bad_usage "--release must be a version tag such as v0.2.0"
  if [[ -n $ref ]]; then
    ((build)) || bad_usage "--ref needs --build: images are published for release tags only"
    [[ -z $release ]] || bad_usage "give --release or --ref, not both"
    [[ $ref =~ $tag_pattern || $ref =~ ^[0-9a-f]{40}$ ]] ||
      bad_usage "--ref must be a release tag or a full commit ID, never a branch"
  else
    [[ -n $release ]] || bad_usage "--release is required (or --build --ref)"
    ref=$release
  fi
  [[ -n $email || -f $work/terraform.tfvars ]] || bad_usage "--email is required on the first run"
  [[ -z $email || $email =~ ^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$ ]] || bad_usage "--email is not an address"
  [[ $budget =~ ^[1-9][0-9]*$ ]] || bad_usage "--budget must be a whole number of dollars"
  [[ -z $instance_type || $instance_type =~ ^[a-z]+[0-9]+g[a-z-]*\.[a-z0-9-]+$ ]] ||
    bad_usage "--instance-type must be a Graviton type such as t4g.small"
fi

export AWS_REGION=$region AWS_DEFAULT_REGION=$region AWS_PAGER=''
# Providers are large and CloudShell's home holds about 1 GB, so they go to /tmp and are fetched again when needed.
export TF_DATA_DIR=/tmp/streamcore-demo-terraform/$region
src=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

for tool in aws curl unzip sha256sum openssl python3 git base64; do
  command -v "$tool" >/dev/null || die "$tool is not installed (run this in AWS CloudShell)"
done

if ((destroy)); then
  [[ -f $work/terraform.tfstate ]] || die "no Terraform state in $work: nothing to destroy from here. \
State is per region: check --region, and open CloudShell in the same region as before."
else
  # The host runs the files of $ref, so Terraform must too.
  head=$(git -C "$src" rev-parse HEAD 2>/dev/null) || die "run this script from a git clone of $repository (see --help)"
  wanted=$(git -C "$src" rev-parse --verify --quiet "$ref^{commit}") || die "$ref is not in this clone"
  [[ $head == "$wanted" ]] || die "this clone is not at $ref: git clone --depth 1 --branch <tag> $repository"
fi

echo "== AWS account"
aws sts get-caller-identity --query '[Account,Arn]' --output text

# Terraform, pinned and checked.
bin=$HOME/.streamcore-demo/bin
terraform=$bin/terraform
if ! "$terraform" version 2>/dev/null | grep -x "Terraform v$terraform_version" >/dev/null; then
  case $(uname -m) in
    x86_64) arch=amd64 sha=$terraform_sha256_amd64 ;;
    aarch64 | arm64) arch=arm64 sha=$terraform_sha256_arm64 ;;
    *) die "unsupported architecture $(uname -m)" ;;
  esac
  echo "== Installing Terraform $terraform_version"
  download=$(mktemp -d)
  curl -fsSL -o "$download/terraform.zip" \
    "https://releases.hashicorp.com/terraform/$terraform_version/terraform_${terraform_version}_linux_$arch.zip"
  echo "$sha  $download/terraform.zip" | sha256sum --check --status || die "Terraform download has the wrong digest"
  mkdir -p "$bin"
  unzip -oq "$download/terraform.zip" terraform -d "$bin"
  rm -rf "${download:?}"
fi

# The working directory keeps the state; the configuration in it is replaced on every run.
umask 077
mkdir -p "$work"
if ((!destroy)); then
  rm -f "${work:?}"/*.tf
  cp "$src"/*.tf "$src/user_data.sh.tftpl" "$src/.terraform.lock.hcl" "$work/"
  if [[ -z $email ]]; then
    email=$(sed -n 's/^budget_alert_emails = \["\(.*\)"\]$/\1/p' "$work/terraform.tfvars")
  fi
  # A build does not fit in 2 GiB.
  if [[ -z $instance_type ]] && ((build)); then instance_type=t4g.medium; fi
  {
    echo "region = \"$region\""
    echo "demo = true"
    echo "budget_monthly_usd = $budget"
    echo "budget_alert_emails = [\"$email\"]"
    if [[ -n $instance_type ]]; then echo "instance_type = \"$instance_type\""; fi
  } >"$work/terraform.tfvars"
fi

tf() { "$terraform" -chdir="$work" "$@"; }
approve=()
if ((yes)); then approve=(-auto-approve); fi

tf init -input=false -lockfile=readonly >/dev/null

if ((destroy)); then
  tf destroy "${approve[@]}" || die "destroy did not finish. A bucket that holds backups or locked anchors cannot be \
deleted: see 'Destroy' in deploy/terraform/aws/README.md."
  echo "Destroyed. Nothing of this demo is billed any more. The state stays in $work."
  exit 0
fi

# Without state, a second run would create a second host. That happens when CloudShell deleted the home directory
# (after 120 days without use).
resources=$(tf state list 2>/dev/null) || resources=''
if [[ -z $resources ]]; then
  existing=$(aws ec2 describe-instances --query 'Reservations[].Instances[].InstanceId' --output text --filters \
    Name=tag:Project,Values=streamcore Name=instance-state-name,Values=pending,running,stopping,stopped)
  [[ -z $existing ]] || die "instance $existing already exists but $work has no state for it. Restore your copy of \
terraform.tfstate there, or delete the old resources (docs/runbooks/public-demo.md)."
fi

echo "== Terraform apply (costs: docs/runbooks/public-demo.md)"
tf apply "${approve[@]}"
instance=$(tf output -raw instance_id)
domain=$(tf output -raw domain_name)

echo "== Waiting for the host's SSM agent"
online=''
for _ in $(seq 90); do
  online=$(aws ssm describe-instance-information --filters "Key=InstanceIds,Values=$instance" \
    --query 'InstanceInformationList[0].PingStatus' --output text)
  [[ $online == Online ]] && break
  sleep 10
done
[[ $online == Online ]] || die "the SSM agent of $instance did not come online in 15 minutes; run this script again"

# The setup token comes back encrypted to a key that exists only for this run.
tmp=$(mktemp -d)
trap 'rm -rf "${tmp:?}"' EXIT
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out "$tmp/key.pem" 2>/dev/null
pubkey=$(openssl pkey -in "$tmp/key.pem" -pubout | base64 -w0)
mode=images
if ((build)); then mode=build; fi

# $ref and $mode were validated above; they and the base64 key hold no shell metacharacter.
python3 - "$ref" "$mode" "$pubkey" "$repository" >"$tmp/parameters.json" <<'PY'
import json, sys

ref, mode, key, repository = sys.argv[1:5]
script = f"""set -eu
export HOME=/root
cloud-init status --wait >/dev/null || true
docker compose version >/dev/null || {{ echo 'first boot failed: see /var/log/cloud-init-output.log' >&2; exit 1; }}
cd /opt/streamcore/app
[ -d .git ] || git init -q
git fetch -q --depth 1 {repository} {ref}
git -c advice.detachedHead=false checkout -q --force FETCH_HEAD
bash deploy/terraform/aws/host-install.sh {ref} {mode} {key}
"""
print(json.dumps({"commands": script.splitlines(), "executionTimeout": ["3600"]}))
PY

echo "== Installing on the host (this takes a few minutes; longer with --build)"
command_id=$(aws ssm send-command --instance-ids "$instance" --document-name AWS-RunShellScript \
  --comment "StreamCore $mode" --parameters "file://$tmp/parameters.json" --query Command.CommandId --output text)
status=Pending
for _ in $(seq 370); do
  sleep 10
  status=$(aws ssm get-command-invocation --command-id "$command_id" --instance-id "$instance" \
    --query Status --output text 2>/dev/null) || status=Pending
  case $status in Pending | InProgress | Delayed) ;; *) break ;; esac
done
output=$(aws ssm get-command-invocation --command-id "$command_id" --instance-id "$instance" \
  --query StandardOutputContent --output text)
grep -v '^TOKEN_ENC=' <<<"$output" || true
if [[ $status != Success ]]; then
  aws ssm get-command-invocation --command-id "$command_id" --instance-id "$instance" \
    --query StandardErrorContent --output text >&2
  die "the install on the host ended with status $status; fix the cause and run this script again"
fi

echo "== Waiting for https://$domain (the certificate is issued on first start)"
ready=0
for _ in $(seq 60); do
  if curl -fsS --max-time 10 -o /dev/null "https://$domain/health/ready" 2>/dev/null; then
    ready=1
    break
  fi
  sleep 10
done
((ready)) || die "https://$domain/health/ready did not answer in 10 minutes. On the host \
(aws ssm start-session --region $region --target $instance): \
cd /opt/streamcore/app/deploy/production && docker compose logs caddy"

setup=$(curl -fsS --max-time 10 "https://$domain/api/v1/auth/setup")
echo
echo "StreamCore is running at https://$domain"
if python3 -c 'import json,sys; sys.exit(0 if json.loads(sys.argv[1])["setupTokenRequired"] else 1)' "$setup"; then
  token=$(sed -n 's/^TOKEN_ENC=//p' <<<"$output" | base64 -d |
    openssl pkeyutl -decrypt -inkey "$tmp/key.pem" -pkeyopt rsa_padding_mode:oaep -pkeyopt rsa_oaep_md:sha256)
  echo "Open https://$domain/register now and paste this one-time setup token to create the owner account:"
  echo
  echo "    $token"
  echo
  echo "Do not share it. While no account exists, running this script again prints it again."
else
  echo "An account already exists, so the setup token is no longer used."
fi
echo "Keep a copy of $work/terraform.tfstate (CloudShell: Actions, Download file)."
