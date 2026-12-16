#!/usr/bin/env bash
# Checks that a running LIPAS host has everything it needs: services and
# nightly jobs, containers, search indices, the site and both APIs through
# the proxy, the certificate, backups, disk and mail. Changes nothing.
#
#   sudo bash infra/host/verify-host.sh <test|prod>
#
# Run it after a deploy on a new host, after a move, and whenever in doubt.
# Without sudo it skips what needs root (containers, backups, mail) and says
# so. Exits 1 if anything failed; warnings alone exit 0.
#
# Before the DNS change of a move, the names are checked against this host
# (curl --resolve), not against what DNS says.
set -uo pipefail

LIPAS_DIR=${LIPAS_DIR:-/var/lipas}
BACKUP_DIR=${BACKUP_DIR:-/data/backups}

case ${1:-} in
  test) SITE=test.lipas.fi API=api.test.lipas.fi ;;
  prod) SITE=lipas.fi API=api.lipas.fi ;;
  *) sed -n '2,/^set -uo/p' "$0" | sed '$d; s/^# \{0,1\}//' >&2; exit 2 ;;
esac

# The long-running services. The proxy's service name comes from .env.sh.
SERVICES=(postgres elasticsearch backend worker mapproxy geoserver kibana
  logstash osrm-car osrm-bicycle osrm-foot)
# Filled by: the deploy's reindex; lipas-job@reindex-legacy-api;
# lipas-job@reindex; saves (and the move, which carries the index along).
INDEXES=(sports_sites_current legacy_sports_sites_current analytics lois)

fails=0 warns=0
step() { echo; echo "== $*"; }
ok() { echo "  ok    $*"; }
warn() { echo "  WARN  $*"; ((warns++)); }
fail() { echo "  FAIL  $*"; ((fails++)); }
skip() { echo "  skip  $*"; }

# ---------------------------------------------------------------------------
step "Services and nightly jobs"
if ! command -v systemctl >/dev/null; then
  skip "no systemd here"
else
  if [[ $(systemctl is-enabled lipas.service 2>/dev/null) == enabled &&
        $(systemctl is-active lipas.service 2>/dev/null) == active ]]; then
    ok "lipas.service enabled and active"
  else
    fail "lipas.service is not enabled and active (infra/host/README.md, step 8)"
  fi

  shopt -s nullglob
  timers=("$LIPAS_DIR"/infra/systemd/lipas-*.timer)
  ((${#timers[@]})) || fail "no timer files in $LIPAS_DIR/infra/systemd"
  for f in "${timers[@]}"; do
    timer=$(basename "$f")
    job=$(sed -n 's/^Unit=//p' "$f")
    if [[ $(systemctl is-enabled "$timer" 2>/dev/null) != enabled ||
          $(systemctl is-active "$timer" 2>/dev/null) != active ]]; then
      fail "$timer is not enabled and active (infra/host/README.md, step 8)"
      continue
    fi
    result=$(systemctl show "$job" -p Result --value 2>/dev/null)
    last=$(systemctl show "$job" -p ExecMainExitTimestamp --value 2>/dev/null)
    state=$(systemctl show "$job" -p ActiveState --value 2>/dev/null)
    if [[ $state == activating ]]; then
      ok "$timer: $job is running now"
    elif [[ -z $last ]]; then
      warn "$timer: $job hasn't run yet"
    elif [[ $result == success ]]; then
      ok "$timer: last run $last"
    else
      fail "$timer: last run $last ended in '$result' (journalctl -u $job)"
    fi
  done
  shopt -u nullglob

  if [[ $(systemctl is-enabled certbot-renew.timer 2>/dev/null) == enabled ]]; then
    ok "certbot-renew.timer enabled"
  else
    warn "certbot-renew.timer not enabled: fine only while the certificate comes from elsewhere"
  fi
fi

# ---------------------------------------------------------------------------
step "Containers"
if ! docker info >/dev/null 2>&1; then
  skip "no access to Docker (run with sudo)"
else
  proxy=
  if [[ -r $LIPAS_DIR/.env.sh ]]; then
    proxy=$(bash -c 'source "$1" >/dev/null 2>&1; echo "${LIPAS_PROXY_SERVICE:-}"' _ "$LIPAS_DIR/.env.sh")
  fi
  [[ -n $proxy ]] || warn "LIPAS_PROXY_SERVICE not readable from .env.sh; the proxy isn't checked"

  # service, name, state, status ("Up 2 hours (healthy)"), one-off?
  listing=$(docker ps -a --filter label=com.docker.compose.project=lipas \
    --format '{{.Label "com.docker.compose.service"}}	{{.Names}}	{{.State}}	{{.Status}}	{{.Label "com.docker.compose.oneoff"}}')
  for svc in "${SERVICES[@]}" ${proxy:+"$proxy"}; do
    line=$(awk -F'\t' -v s="$svc" '$1 == s && $5 != "True" && $2 ~ /^lipas-/' <<<"$listing" | head -n 1)
    if [[ -z $line ]]; then
      fail "$svc: no container"
      continue
    fi
    IFS=$'\t' read -r _ name state status _ <<<"$line"
    if [[ $state != running ]]; then
      fail "$name is $state"
    elif [[ $status == *unhealthy* ]]; then
      fail "$name is running but unhealthy"
    elif [[ $status == *"health: starting"* ]]; then
      warn "$name is still starting"
    else
      ok "$name: $status"
    fi
  done

  # Replacements that Compose created under a temporary name and never
  # finished ("<id>_lipas-…"), and anything else stopped in the project.
  while IFS=$'\t' read -r svc name state status oneoff; do
    [[ -n $name ]] || continue
    if [[ $name =~ ^[0-9a-f]{12}_ ]]; then
      fail "$name ($state): a half-finished replacement; once its service runs: docker rm $name"
    elif [[ $state != running && $oneoff != True ]]; then
      case " ${SERVICES[*]} $proxy " in
        *" $svc "*) ;; # reported above
        *) warn "$name is $state" ;;
      esac
    elif [[ $state != running ]]; then
      warn "$name: a stopped one-off container of $svc (docker rm $name)"
    fi
  done <<<"$listing"

  # The deploy runs Compose inside the runner. A Compose version other than
  # the host's recreates the running services on every deploy and job.
  runner=$(docker ps --filter label=com.docker.compose.project=lipas-runner --format '{{.Names}}' | head -n 1)
  if [[ -z $runner ]]; then
    warn "no runner container (infra/runner/README.md)"
  else
    host_v=$(docker compose version --short 2>/dev/null)
    runner_v=$(docker exec "$runner" docker compose version --short 2>/dev/null)
    if [[ -n $host_v && $host_v == "$runner_v" ]]; then
      ok "the runner's Compose is the host's ($host_v)"
    else
      fail "the runner's Compose (${runner_v:-?}) is not the host's (${host_v:-?}): copy infra/runner/docker-compose.yml to the runner again"
    fi
  fi
fi

# ---------------------------------------------------------------------------
step "Search indices"
es() { curl -sf --max-time 10 "localhost:9200/$1"; }
if ! es "" >/dev/null; then
  fail "Elasticsearch doesn't answer on localhost:9200"
else
  # Each name is an alias of a dated index once its reindex has run, or,
  # for lois before the LOI reindex exists, an index. Either way it must
  # have documents: an empty one is what the backend's start creates when
  # nothing has filled it.
  for name in "${INDEXES[@]}"; do
    count=$(es "$name/_count" | sed -n 's/.*"count":\([0-9]*\).*/\1/p')
    idx=$(es "_cat/aliases/$name?h=index" | head -n 1)
    what=${idx:+"$name → $idx"}
    what=${what:-"$name (an index, not an alias)"}
    if [[ -z $count ]]; then
      fail "$name doesn't exist"
    elif ((count == 0)); then
      fail "$what is empty"
    else
      ok "$what: $count documents"
    fi
  done
fi

# ---------------------------------------------------------------------------
step "Through the proxy, as $SITE and $API"
at() { echo "--resolve $1:443:127.0.0.1 --resolve $1:80:127.0.0.1"; }
# shellcheck disable=SC2046 # at() returns separate options on purpose
code=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' --max-time 10 $(at "$SITE") "http://$SITE/")
if [[ $code == 301\ https://$SITE/* ]]; then
  ok "http → https"
else
  fail "http://$SITE/ answered '$code', not a redirect to https"
fi
# Without -k: the certificate must be valid for the name.
# shellcheck disable=SC2046
if out=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 15 $(at "$SITE") "https://$SITE/" 2>&1) &&
   [[ $out == 200 ]]; then
  ok "https://$SITE/ answers, with a valid certificate"
else
  fail "https://$SITE/: $out"
fi
# shellcheck disable=SC2046
body=$(curl -sk --max-time 15 $(at "$SITE") "https://$SITE/api/health")
if [[ $body == *'"OK"'* ]]; then
  ok "the backend answers (/api/health)"
else
  fail "https://$SITE/api/health answered '${body:0:80}'"
fi
# The legacy API reads its own index, built only by the nightly job.
# -k: the API name may be missing from the certificate before DNS has it.
# shellcheck disable=SC2046
body=$(curl -sk --max-time 30 $(at "$API") "https://$API/v1/sports-places?pageSize=1")
if [[ $body == '[{"sportsPlaceId":'* ]]; then
  ok "the legacy API answers with sites (https://$API/v1/)"
else
  fail "https://$API/v1/sports-places answered '${body:0:80}': lipas-job@reindex-legacy-api"
fi

# ---------------------------------------------------------------------------
step "Certificate"
end=$(echo | openssl s_client -connect 127.0.0.1:443 -servername "$SITE" 2>/dev/null |
  openssl x509 -noout -enddate 2>/dev/null | cut -d= -f2)
if [[ -z $end ]]; then
  fail "no certificate served for $SITE"
else
  days=$(( ($(date -d "$end" +%s) - $(date +%s)) / 86400 ))
  issuer=$(echo | openssl s_client -connect 127.0.0.1:443 -servername "$SITE" 2>/dev/null |
    openssl x509 -noout -issuer 2>/dev/null | sed 's/.*O *= *\([^,]*\).*/\1/')
  if ((days < 7)); then
    fail "expires in $days days ($end, $issuer)"
  elif ((days < 21)); then
    warn "expires in $days days ($end, $issuer); renewal is due"
  else
    ok "valid for $days more days ($issuer)"
  fi
fi

# ---------------------------------------------------------------------------
step "Backups"
if [[ ! -r $BACKUP_DIR && -e $BACKUP_DIR ]]; then
  skip "$BACKUP_DIR not readable (run with sudo)"
else
  newest=$(find "$BACKUP_DIR" -maxdepth 1 -name 'lipas-*.dump' -size +0 -printf '%T@ %p\n' 2>/dev/null |
    sort -n | tail -n 1)
  if [[ -z $newest ]]; then
    warn "no dumps in $BACKUP_DIR yet (lipas-backup-db.timer runs at 02:00)"
  else
    age_h=$(( ($(date +%s) - ${newest%%.*}) / 3600 ))
    file=${newest#* }
    size=$(du -h "$file" | cut -f1)
    if ((age_h > 26)); then
      fail "newest dump is $age_h hours old: $file"
    else
      ok "newest dump $age_h h old, $size: $(basename "$file")"
    fi
  fi
fi

# ---------------------------------------------------------------------------
step "Disk"
for mount in / /data; do
  use=$(df --output=pcent "$mount" 2>/dev/null | tail -n 1 | tr -dc 0-9)
  [[ -n $use ]] || continue
  if ((use >= 90)); then
    fail "$mount is $use% full"
  elif ((use >= 80)); then
    warn "$mount is $use% full"
  else
    ok "$mount $use% used"
  fi
done

# ---------------------------------------------------------------------------
step "Mail"
if [[ ! -r $LIPAS_DIR/.env.sh ]]; then
  skip "$LIPAS_DIR/.env.sh not readable (run with sudo)"
else
  # The server's name stays unprinted, like every value in .env.sh.
  smtp=$(bash -c 'source "$1" >/dev/null 2>&1; echo "${SMTP_HOST:-} ${SMTP_PORT:-25}"' _ "$LIPAS_DIR/.env.sh")
  read -r smtp_host smtp_port <<<"$smtp"
  if [[ -z $smtp_host ]]; then
    fail "SMTP_HOST is not set in .env.sh"
  elif timeout 5 bash -c 'exec 3<>"/dev/tcp/$1/$2"' _ "$smtp_host" "$smtp_port" 2>/dev/null; then
    ok "the SMTP server in .env.sh accepts connections on port $smtp_port"
  else
    fail "the SMTP server in .env.sh doesn't accept connections on port $smtp_port: no mail goes out"
  fi
fi

echo
if ((fails)); then
  echo "$fails failed, $warns warnings"
  exit 1
fi
if ((warns)); then echo "All good, $warns warnings"; else echo "All good"; fi
