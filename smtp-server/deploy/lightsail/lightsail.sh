#!/usr/bin/env bash
# shellcheck disable=SC2016,SC2029  # remote commands are meant to expand on the server
# Creates and manages the SMTP server on AWS Lightsail with a static IP.
# Needs: AWS CLI v2 (configured with credentials), ssh, scp, and a JDK 11+ to build the jar.
#
#   ./lightsail.sh create    create the instance + static IP + firewall
#   ./lightsail.sh deploy    build and install/upgrade the server on it
#   ./lightsail.sh dns       print every DNS record to publish
#   ./lightsail.sh doctor    run the deliverability checks on the server
#   ./lightsail.sh status | logs | ssh | bundles | destroy
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
PROJECT="$(cd "$HERE/../.." && pwd)"
ENV_FILE="${LIGHTSAIL_ENV:-$HERE/lightsail.env}"
SSH_USER="${SSH_USER:-ec2-user}"

die() { echo "error: $*" >&2; exit 1; }
log() { echo "==> $*"; }

load_env() {
	[[ -f "$ENV_FILE" ]] || die "$ENV_FILE not found. Copy lightsail.env.example to lightsail.env and fill it in."
	# shellcheck source=/dev/null
	source "$ENV_FILE"
	: "${DOMAIN:?set DOMAIN in lightsail.env}" "${MAIL_HOST:?set MAIL_HOST}" "${AWS_REGION:?}" "${INSTANCE_NAME:?}"
	: "${STATIC_IP_NAME:?}" "${BUNDLE_ID:?}" "${BLUEPRINT_ID:?}" "${AVAILABILITY_ZONE:?}"
	DKIM_SELECTOR="${DKIM_SELECTOR:-mail}"
	ADMIN_CIDR="${ADMIN_CIDR:-0.0.0.0/0}"
	APP_CIDRS="${APP_CIDRS:-}"
	[[ "$DOMAIN" != yourdomain.com ]] || die "set DOMAIN in $ENV_FILE"
	if [[ -n "$APP_CIDRS" ]]; then
		[[ -n "${SMTP_AUTH_USER:-}" && -n "${SMTP_AUTH_PASSWORD:-}" && "$SMTP_AUTH_PASSWORD" != change-me* ]] ||
			die "APP_CIDRS is set, so SMTP_AUTH_USER and a real SMTP_AUTH_PASSWORD are required"
	fi
	export AWS_REGION AWS_DEFAULT_REGION="$AWS_REGION"
	[[ -z "${AWS_PROFILE:-}" ]] || export AWS_PROFILE
	KEY_FILE="${KEY_FILE:-$HOME/.ssh/lightsail-$AWS_REGION.pem}"
}

ls_() { aws lightsail "$@"; }

static_ip() {
	ls_ get-static-ip --static-ip-name "$STATIC_IP_NAME" --query 'staticIp.ipAddress' --output text 2>/dev/null || true
}

require_ip() {
	IP="$(static_ip)"
	[[ -n "$IP" && "$IP" != None ]] || die "static IP $STATIC_IP_NAME not found; run ./lightsail.sh create first"
}

ssh_opts() {
	echo -i "$KEY_FILE" -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="$HOME/.ssh/known_hosts" \
		-o ConnectTimeout=15
}

remote() {
	# shellcheck disable=SC2046
	ssh $(ssh_opts) "$SSH_USER@$IP" "$@"
}

download_key() {
	if [[ -f "$KEY_FILE" ]]; then
		return
	fi
	log "Downloading the Lightsail default SSH key for $AWS_REGION to $KEY_FILE"
	mkdir -p "$(dirname "$KEY_FILE")"
	umask 077
	ls_ download-default-key-pair --query 'privateKeyBase64' --output text >"$KEY_FILE.tmp"
	if ! grep -q -- '-----BEGIN' "$KEY_FILE.tmp"; then
		base64 -d "$KEY_FILE.tmp" >"$KEY_FILE.dec" && mv "$KEY_FILE.dec" "$KEY_FILE.tmp"
	fi
	mv "$KEY_FILE.tmp" "$KEY_FILE"
	chmod 600 "$KEY_FILE"
}

port_infos_json() {
	local json='[{"fromPort":22,"toPort":22,"protocol":"tcp","cidrs":["'"$ADMIN_CIDR"'"]}'
	if [[ -n "$APP_CIDRS" ]]; then
		local list="" c
		IFS=',' read -ra cidrs <<<"$APP_CIDRS"
		for c in "${cidrs[@]}"; do
			c="$(echo "$c" | tr -d '[:space:]')"
			[[ -z "$c" ]] || list+="${list:+,}\"$c\""
		done
		json+=',{"fromPort":2525,"toPort":2525,"protocol":"tcp","cidrs":['"$list"']}'
	fi
	echo "$json]"
}

cmd_bundles() {
	load_env
	echo "Linux plans in $AWS_REGION (use one WITHOUT 'ipv6' in the id, so it has a public IPv4):"
	ls_ get-bundles --query 'bundles[?isActive && contains(supportedPlatforms, `LINUX_UNIX`)].[bundleId,price,ramSizeInGb,diskSizeInGb,transferPerMonthInGb]' \
		--output table
}

cmd_create() {
	load_env
	command -v aws >/dev/null || die "AWS CLI v2 is required: https://aws.amazon.com/cli/"
	[[ "$BUNDLE_ID" != *ipv6* ]] || die "$BUNDLE_ID is IPv6-only; mail delivery needs a public IPv4 plan"
	local found
	found="$(ls_ get-bundles --query "bundles[?bundleId=='$BUNDLE_ID'].bundleId" --output text)"
	[[ "$found" == "$BUNDLE_ID" ]] || die "plan $BUNDLE_ID not offered; run ./lightsail.sh bundles"
	found="$(ls_ get-blueprints --query "blueprints[?blueprintId=='$BLUEPRINT_ID'].blueprintId" --output text)"
	[[ "$found" == "$BLUEPRINT_ID" ]] || die "blueprint $BLUEPRINT_ID not offered in $AWS_REGION"

	download_key

	if ls_ get-instance --instance-name "$INSTANCE_NAME" >/dev/null 2>&1; then
		log "Instance $INSTANCE_NAME already exists"
	else
		log "Creating instance $INSTANCE_NAME ($BUNDLE_ID, $BLUEPRINT_ID) in $AVAILABILITY_ZONE"
		ls_ create-instances --instance-names "$INSTANCE_NAME" --availability-zone "$AVAILABILITY_ZONE" \
			--blueprint-id "$BLUEPRINT_ID" --bundle-id "$BUNDLE_ID" \
			--tags key=purpose,value=smtp >/dev/null
	fi

	log "Waiting for the instance to be running"
	local state=""
	for _ in $(seq 1 60); do
		state="$(ls_ get-instance-state --instance-name "$INSTANCE_NAME" --query 'state.name' --output text)"
		[[ "$state" == running ]] && break
		sleep 5
	done
	[[ "$state" == running ]] || die "instance is '$state' after 5 minutes"

	if [[ -z "$(static_ip)" || "$(static_ip)" == None ]]; then
		log "Allocating static IP $STATIC_IP_NAME"
		ls_ allocate-static-ip --static-ip-name "$STATIC_IP_NAME" >/dev/null
	fi
	local attached
	attached="$(ls_ get-static-ip --static-ip-name "$STATIC_IP_NAME" --query 'staticIp.attachedTo' --output text)"
	if [[ "$attached" != "$INSTANCE_NAME" ]]; then
		log "Attaching static IP to $INSTANCE_NAME"
		ls_ attach-static-ip --static-ip-name "$STATIC_IP_NAME" --instance-name "$INSTANCE_NAME" >/dev/null
	fi
	require_ip

	log "Setting the firewall: 22 from $ADMIN_CIDR${APP_CIDRS:+, 2525 from $APP_CIDRS}; everything else closed"
	ls_ put-instance-public-ports --instance-name "$INSTANCE_NAME" --port-infos "$(port_infos_json)" >/dev/null

	log "Waiting for SSH on $IP"
	for _ in $(seq 1 30); do
		remote true 2>/dev/null && break
		sleep 5
	done

	cat <<MSG

Instance ready. Static IP: $IP

Next steps:
 1. DNS: add an A record   $MAIL_HOST -> $IP   (the rest comes after deploy: ./lightsail.sh dns)
 2. AWS: request port 25 + reverse DNS (takes ~1-2 days) at
      https://aws-portal.amazon.com/gp/aws/html-forms-controller/contactus/ec2-email-limit-rdns-request
    Give: Elastic/static IP $IP, reverse DNS $MAIL_HOST, and a short use case, e.g.
    "Transactional email (order confirmations, password resets) to our own customers from $DOMAIN.
     SPF, DKIM and DMARC are configured; hard bounces are suppressed automatically."
 3. Install the server:   ./lightsail.sh deploy
MSG
}

cmd_deploy() {
	load_env
	require_ip
	download_key
	log "Building the jar"
	"$PROJECT/build.sh" >/dev/null
	local stage
	stage="$(mktemp -d)"
	trap 'rm -rf "$stage"' RETURN
	cp "$PROJECT/target/local-smtp-server.jar" "$HERE/remote/provision.sh" "$HERE/remote/local-smtp.service" "$stage/"
	{
		printf 'DOMAIN=%q\n' "$DOMAIN"
		printf 'MAIL_HOST=%q\n' "$MAIL_HOST"
		printf 'PUBLIC_IP=%q\n' "$IP"
		printf 'DKIM_SELECTOR=%q\n' "$DKIM_SELECTOR"
		if [[ -n "$APP_CIDRS" ]]; then
			printf 'LISTEN_HOST=0.0.0.0\nAUTH_USER=%q\nAUTH_PASSWORD=%q\n' "$SMTP_AUTH_USER" "$SMTP_AUTH_PASSWORD"
		else
			printf 'LISTEN_HOST=127.0.0.1\nAUTH_USER=\nAUTH_PASSWORD=\n'
		fi
		printf 'WEBHOOK_URL=%q\n' "${WEBHOOK_URL:-}"
		printf 'MAX_PER_DOMAIN_PER_HOUR=%q\n' "${MAX_PER_DOMAIN_PER_HOUR:-50}"
		printf 'RESET_CONFIG=%q\n' "${RESET_CONFIG:-0}"
	} >"$stage/deploy.env"
	chmod 600 "$stage/deploy.env"

	log "Copying to $IP"
	remote 'rm -rf ~/smtp-deploy && mkdir -m 700 ~/smtp-deploy'
	# shellcheck disable=SC2046
	scp -q $(ssh_opts) "$stage"/* "$SSH_USER@$IP:smtp-deploy/"
	log "Installing (Java, swap, service, DKIM key, config)"
	local out
	out="$(remote 'sudo bash ~/smtp-deploy/provision.sh; rc=$?; rm -rf ~/smtp-deploy; exit $rc')"
	echo "$out" | grep -v '^DKIM_RECORD='
	echo "$out" | sed -n 's/^DKIM_RECORD=//p' >"$HERE/.dkim-record"
	echo
	cmd_dns_inner
	echo "Then check everything with:  ./lightsail.sh doctor"
}

cmd_dns_inner() {
	local dkim=""
	[[ -s "$HERE/.dkim-record" ]] && dkim="$(cat "$HERE/.dkim-record")"
	cat <<MSG
DNS records to publish for $DOMAIN (at your domain registrar / DNS host):

  $MAIL_HOST.            A     $IP
  $DOMAIN.               TXT   "v=spf1 ip4:$IP -all"
       (if $DOMAIN already has a "v=spf1" record, add ip4:$IP to it instead of creating a second one)
  _dmarc.$DOMAIN.        TXT   "v=DMARC1; p=none; rua=mailto:dmarc@$DOMAIN"
MSG
	if [[ -n "$dkim" ]]; then
		echo "  ${dkim%% TXT *}.  TXT   ${dkim#* TXT }"
	else
		echo "  (DKIM record: run ./lightsail.sh deploy first)"
	fi
	cat <<MSG

Reverse DNS (PTR) for $IP -> $MAIL_HOST is set by AWS through the port 25 request form.

MSG
}

cmd_dns() {
	load_env
	require_ip
	if [[ ! -s "$HERE/.dkim-record" ]] && [[ -f "$KEY_FILE" ]]; then
		local pub
		pub="$(remote 'sudo java -cp /opt/smtp/local-smtp-server.jar com.swagspring.smtp.Main dkim-record --key /etc/smtp/dkim.pem' 2>/dev/null || true)"
		[[ -z "$pub" ]] || echo "$DKIM_SELECTOR._domainkey.$DOMAIN TXT \"v=DKIM1; k=rsa; p=$pub\"" >"$HERE/.dkim-record"
	fi
	cmd_dns_inner
}

cmd_doctor() {
	load_env
	require_ip
	remote "sudo -u smtp java -jar /opt/smtp/local-smtp-server.jar doctor --config /etc/smtp/smtp.properties --domain $(printf %q "$DOMAIN")"
}

cmd_status() {
	load_env
	require_ip
	echo "Static IP: $IP   Instance: $INSTANCE_NAME   Region: $AWS_REGION"
	remote 'systemctl status local-smtp --no-pager -l | head -15; echo; echo "Queued messages: $(sudo ls /var/lib/smtp/spool 2>/dev/null | grep -c "\.env$")"; echo "Suppressed addresses: $(sudo cat /var/lib/smtp/suppressed.txt 2>/dev/null | wc -l)"; echo "Last deliveries:"; sudo tail -n 5 /var/lib/smtp/deliveries.jsonl 2>/dev/null || true'
}

cmd_logs() {
	load_env
	require_ip
	remote 'sudo journalctl -u local-smtp -f -n 100'
}

cmd_ssh() {
	load_env
	require_ip
	# shellcheck disable=SC2046
	exec ssh $(ssh_opts) "$SSH_USER@$IP"
}

cmd_destroy() {
	load_env
	echo "This deletes instance $INSTANCE_NAME (queued mail, DKIM key and logs on it are lost)."
	echo "The static IP $STATIC_IP_NAME is KEPT unless you also answer yes below: its sending reputation"
	echo "and reverse DNS stay with it, but an unattached static IP is billed hourly."
	read -r -p "Type the instance name to delete it: " answer
	[[ "$answer" == "$INSTANCE_NAME" ]] || die "aborted"
	ls_ delete-instance --instance-name "$INSTANCE_NAME" >/dev/null
	log "Instance deleted"
	read -r -p "Also release static IP $STATIC_IP_NAME? (yes/no) " answer
	if [[ "$answer" == yes ]]; then
		ls_ release-static-ip --static-ip-name "$STATIC_IP_NAME" >/dev/null
		log "Static IP released"
	fi
}

case "${1:-help}" in
create) cmd_create ;;
deploy) cmd_deploy ;;
dns) cmd_dns ;;
doctor) cmd_doctor ;;
status) cmd_status ;;
logs) cmd_logs ;;
ssh) cmd_ssh ;;
bundles) cmd_bundles ;;
destroy) cmd_destroy ;;
*) sed -n '3,11p' "$0" | sed 's/^# \{0,1\}//' ;;
esac
