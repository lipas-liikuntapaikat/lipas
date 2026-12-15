#!/usr/bin/env bash
# Let's Encrypt certificates for the LIPAS nginx proxy, with certbot on the
# host (the EPEL package). See README.md in this folder for the whole flow.
#
#   sudo bash infra/host/letsencrypt.sh <env> <command> [--expect-ip ADDR] [--email ADDR]
#
# env:
#   test   test.lipas.fi
#   prod   the production names (lipas.fi, liikuntapaikat.fi and friends)
#
# commands, in the order a new host needs them:
#   network-test  Before nginx runs: certbot answers on port 80 itself and
#                 Let's Encrypt's staging server validates every name.
#                 Proves DNS, firewalls and outbound access. Issues nothing.
#   placeholder   Writes a self-signed certificate into certs/ so nginx can
#                 start, but only if certs/ has none.
#   issue         Checks DNS and that nginx serves the challenge folder for
#                 every name, does a staging dry run, then gets the real
#                 certificate, installs it (deploy hook) and enables the
#                 renewal timer. Safe to rerun: an existing certificate that
#                 isn't due is left alone.
#   renew-test    A renewal dry run in a system service, the way the timer
#                 runs it, including the deploy hook; then checks SELinux.
#   status        What certbot holds and what nginx serves.
#
# options:
#   --expect-ip ADDR  issue/network-test: every name must resolve to ADDR.
#                     Use it at the production cutover.
#   --email ADDR      Let's Encrypt account address (policy notices only;
#                     Let's Encrypt no longer sends expiry mail).
set -euo pipefail
# nginx's workers read the challenge files as their own user, so what this
# script creates under the web root must be readable by all. Some hosts set
# umask 027 for everyone, and sudo keeps it.
umask 022

LIPAS_DIR=${LIPAS_DIR:-/var/lipas}
CERTS=$LIPAS_DIR/certs
WEBROOT=$LIPAS_DIR/acme # mounted into the proxy as /var/www/acme
CERT_NAME=lipas         # /etc/letsencrypt/live/lipas, whatever the names
HOOK=/usr/local/sbin/lipas-letsencrypt-deploy-hook
SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

usage() { sed -n '2,/^set -euo/p' "$0" | sed '$d; s/^# \{0,1\}//' >&2; exit 2; }

[[ $# -ge 2 ]] || usage
ENV=$1 CMD=$2
shift 2

case $ENV in
  test)
    # Add api.test.lipas.fi once DNS has it (proxy_dev.conf already serves it).
    DOMAINS=(test.lipas.fi)
    ;;
  prod)
    DOMAINS=(
      lipas.fi www.lipas.fi api.lipas.fi
      liikuntapaikat.lipas.fi uimahallit.lipas.fi jaahallit.lipas.fi
      liikuntapaikat.fi www.liikuntapaikat.fi
    )
    ;;
  *) usage ;;
esac

EXPECT_IP='' EMAIL=''
while [[ $# -gt 0 ]]; do
  case $1 in
    --expect-ip) EXPECT_IP=${2:?--expect-ip needs an address}; shift 2 ;;
    --email) EMAIL=${2:?--email needs an address}; shift 2 ;;
    *) usage ;;
  esac
done

[[ $EUID -eq 0 ]] || { echo "run with sudo" >&2; exit 1; }

DOMAIN_ARGS=()
for d in "${DOMAINS[@]}"; do DOMAIN_ARGS+=(-d "$d"); done

ACCOUNT=(--non-interactive --agree-tos)
if [[ -n $EMAIL ]]; then
  ACCOUNT+=(--email "$EMAIL")
else
  ACCOUNT+=(--register-unsafely-without-email)
fi

step() { echo; echo "== $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

need_certbot() {
  command -v certbot >/dev/null || dnf -y -q install certbot
  command -v dig >/dev/null || dnf -y -q install bind-utils
}

# What each name resolves to, from the zone's own name servers (no caches)
# and through the normal resolver. Fails when a name doesn't resolve, when
# the names point to different addresses (some still at the old server), or
# when --expect-ip is given and doesn't match.
check_dns() {
  step "DNS"
  local d zone ns auth addrs a all=()
  for d in "${DOMAINS[@]}"; do
    zone=$(awk -F. '{print $(NF-1)"."$NF}' <<<"$d")
    ns=$(dig +short +time=3 +tries=2 NS "$zone" 2>/dev/null | awk 'NR==1' || true)
    auth=''
    if [[ -n $ns ]]; then
      # dig prints its errors to stdout too, as ";;" lines.
      auth=$(dig +short +time=3 +tries=2 "$d" @"$ns" 2>/dev/null | grep -v '^;;' | tr '\n' ' ' || true)
    fi
    # Hosts whose network lets only port 443 out can't ask the zone's own
    # servers; the resolver's answer is what counts.
    [[ -n $ns && -z $auth ]] && auth='(no answer)'
    addrs=$(getent ahostsv4 "$d" | awk '{print $1}' | sort -u | tr '\n' ' ' || true)
    printf '  %-26s zone servers: %-32s resolver: %s\n' "$d" "${auth:--}" "${addrs:--}"
    [[ -n $addrs ]] || die "$d does not resolve"
    read -ra a <<<"$addrs"
    all+=("${a[@]}")
  done
  local distinct
  distinct=$(printf '%s\n' "${all[@]}" | sort -u)
  if [[ $(wc -l <<<"$distinct") -gt 1 ]]; then
    die "the names point to different addresses: $(tr '\n' ' ' <<<"$distinct")"
  fi
  if [[ -n $EXPECT_IP && $distinct != "$EXPECT_IP" ]]; then
    die "expected $EXPECT_IP, the names point to $distinct"
  fi
  echo "  all names -> $distinct"
}

# nginx must answer /.well-known/acme-challenge/ from $WEBROOT for every
# name. Checked locally with a probe file, before asking Let's Encrypt.
check_nginx() {
  step "nginx serves the challenge folder"
  local dir=$WEBROOT/.well-known/acme-challenge probe got d ok=yes
  probe=lipas-probe-$RANDOM$RANDOM
  mkdir -p "$dir"
  # Folders an earlier run made under another umask would keep nginx out.
  chmod 755 "$WEBROOT" "$WEBROOT/.well-known" "$dir"
  echo "$probe" > "$dir/$probe"
  for d in "${DOMAINS[@]}"; do
    got=$(curl -s --max-time 5 -H "Host: $d" "http://127.0.0.1/.well-known/acme-challenge/$probe" || true)
    if [[ $got == "$probe" ]]; then
      echo "  ok   $d"
    else
      echo "  FAIL $d (got: ${got:0:60})"
      ok=no
    fi
  done
  rm -f "$dir/$probe"
  [[ $ok == yes ]] || die "nginx doesn't serve $WEBROOT for every name: is the stack running, and does its nginx config have the acme-challenge location?"
}

served_cert() {
  echo | openssl s_client -connect 127.0.0.1:443 -servername "${DOMAINS[0]}" 2>/dev/null |
    openssl x509 -noout -subject -issuer -enddate -ext subjectAltName 2>/dev/null |
    sed 's/^/  /' || echo "  (nothing answers on 127.0.0.1:443)"
}

case $CMD in
  network-test)
    need_certbot
    if [[ -n $(ss -Hltn 'sport = :80') ]]; then
      die "port 80 is in use; network-test is for before nginx runs (use issue once it does)"
    fi
    check_dns
    step "Staging dry run, certbot answering on port 80"
    certbot certonly --standalone --dry-run --cert-name "$CERT_NAME" \
      "${ACCOUNT[@]}" "${DOMAIN_ARGS[@]}"
    ;;

  placeholder)
    if [[ -e $CERTS/server.crt || -e $CERTS/server.key ]]; then
      echo "$CERTS already has a certificate; leaving it alone"
      exit 0
    fi
    mkdir -p "$CERTS"
    san=$(printf 'DNS:%s,' "${DOMAINS[@]}")
    openssl req -x509 -newkey rsa:2048 -nodes -days 30 \
      -subj "/CN=${DOMAINS[0]}" -addext "subjectAltName=${san%,}" \
      -keyout "$CERTS/server.key" -out "$CERTS/server.crt" 2>/dev/null
    chmod 600 "$CERTS/server.key"
    echo "self-signed placeholder for ${DOMAINS[*]} written to $CERTS (valid 30 days)"
    ;;

  issue)
    need_certbot
    check_dns
    check_nginx

    step "Staging dry run"
    certbot certonly --webroot -w "$WEBROOT" --dry-run --cert-name "$CERT_NAME" \
      "${ACCOUNT[@]}" "${DOMAIN_ARGS[@]}"

    step "Deploy hook -> $HOOK"
    install -m 0755 "$SCRIPT_DIR/letsencrypt-deploy-hook.sh" "$HOOK"

    step "Certificate"
    # RSA like the certificates before it, so no old API client meets a new
    # key type. --deploy-hook is saved in the renewal config.
    certbot certonly --webroot -w "$WEBROOT" --cert-name "$CERT_NAME" \
      --key-type rsa --deploy-hook "$HOOK" \
      "${ACCOUNT[@]}" "${DOMAIN_ARGS[@]}"

    step "Renewal timer"
    systemctl enable --now certbot-renew.timer
    systemctl list-timers certbot-renew.timer --no-pager | sed -n 1,2p

    step "nginx now serves"
    served_cert
    echo
    echo "Next: sudo bash $0 $ENV renew-test"
    ;;

  renew-test)
    need_certbot
    [[ -f /etc/letsencrypt/renewal/$CERT_NAME.conf ]] || die "no certificate '$CERT_NAME' yet; run issue first"
    flags=(renew --dry-run --cert-name "$CERT_NAME")
    # Without this a dry run skips the deploy hook. With it, the hook
    # reinstalls the current certificate and reloads nginx: harmless.
    if grep -q -- --run-deploy-hooks < <(certbot --help all 2>/dev/null); then
      flags+=(--run-deploy-hooks)
    else
      echo "NOTE: this certbot can't run deploy hooks in a dry run; the hook is not exercised"
    fi
    step "Renewal dry run as a system service (like the timer)"
    # A system service runs in a different SELinux domain than a sudo shell.
    # ausearch takes the date and the time as two words, in the locale's format.
    since_date=$(date +%x) since_time=$(date +%H:%M:%S)
    systemd-run --quiet --wait --pipe --collect --unit=lipas-certbot-renew-test \
      certbot "${flags[@]}"

    step "The timer's own unit (should find nothing due)"
    systemctl start certbot-renew.service
    systemctl --no-pager --lines=5 status certbot-renew.service | tail -5 || true

    step "SELinux denials since the test started"
    if ausearch -m AVC,USER_AVC -ts "$since_date" "$since_time" -i 2>/dev/null; then
      die "SELinux blocked something above"
    else
      echo "  none"
    fi
    ;;

  status)
    step "certbot"
    certbot certificates --cert-name "$CERT_NAME" 2>/dev/null | sed -n '/Certificate Name/,/Key Path/p' || true
    step "Renewal timer"
    systemctl list-timers certbot-renew.timer --no-pager | sed -n 1,2p || true
    step "nginx serves"
    served_cert
    ;;

  *) usage ;;
esac
