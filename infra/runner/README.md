# LIPAS self-hosted GitHub Actions runner

Runs deploy jobs on the test host (test.lipas.fi) and lipas-prod. The test
host's label is still `lipas-dev`: it took the label over from the old
lipas-dev host, and the workflows target the label, not the host. Design
rationale (why a separate
compose project, why the docker socket, why no PAT on the host):
`docs/wip/deployment-consolidation.md` → "Prod runner design".

## Provision (per host)

```bash
# Explicit modes: some hosts set umask 027 for everyone, and sudo keeps it,
# which would leave you outside the folder.
sudo install -d -m 755 /opt/lipas-runner
sudo install -m 644 /var/lipas/infra/runner/docker-compose.yml /opt/lipas-runner/
sudo install -m 600 /var/lipas/infra/runner/.env.sample /opt/lipas-runner/.env
sudo $EDITOR /opt/lipas-runner/.env   # pin the image tag, set name and label
```

Then a fresh registration token: repo → Settings → Actions → Runners → New
self-hosted runner. Or, with repo admin rights in `gh`, straight from your
machine to a file on the host that only you can read, without it showing
on screen:

```bash
gh api -X POST repos/lipas-liikuntapaikat/lipas/actions/runners/registration-token --jq .token |
  ssh <host> 'umask 077 && cat > ~/.runner-token'
```

On the host, the token into `.env`, then start (a token is valid for an hour):

```bash
[[ -s ~/.runner-token ]] &&
  sudo sed -i "s/^RUNNER_TOKEN=.*/RUNNER_TOKEN=$(cat ~/.runner-token)/" /opt/lipas-runner/.env &&
  rm ~/.runner-token
cd /opt/lipas-runner && sudo docker compose up -d
```

Verify: repo → Settings → Actions → Runners shows the runner as **Idle**, or
`gh api repos/lipas-liikuntapaikat/lipas/actions/runners`.
Then optionally blank `RUNNER_TOKEN` in `.env` — registration lives in the
`runner-state` volume from now on.

> The env var names above are for the `myoung34/github-runner` image. When
> bumping the pinned version, skim its changelog for renamed variables.

## GitHub-side configuration (once)

1. **Runner group** (org → Settings → Actions → Runner groups): put the
   runners in a group restricted to the `lipas` repository, and — if the
   plan offers it — restricted to selected workflows
   (`deploy-dev.yml`, `deploy-prod.yml`, `runner-heartbeat.yml`). This stops
   workflow files on arbitrary branches from targeting the runner labels.
2. **Environment `lipas-prod`** (repo → Settings → Environments): required
   reviewers = the maintainers allowed to approve prod deploys; deployment
   branch policy = `master` only. The deploy job pauses until approved.
3. Keep the default **fork PR protections** for self-hosted runners enabled.

## Operate

- **Health:** the weekly `Runner heartbeat` workflow runs a trivial job on
  every runner and fails on low disk or when the runner is two minor
  releases behind GitHub's latest (it warns at one behind). A heartbeat stuck
  in "queued" means the runner is down.
- **After a change to `docker-compose.yml`** here: copy it to
  `/opt/lipas-runner` again (`sudo install -m 644 …`, as above) and
  `cd /opt/lipas-runner && sudo docker compose up -d`. Not during a deploy:
  recreating the runner cuts its job.
- **Compose version:** the runner uses the host's Compose plugin
  (`/usr/libexec/docker/cli-plugins`, mounted read-only), so a deploy and
  the host's own `docker compose` are always the same version.
  `sudo docker exec lipas-runner-runner-1 docker compose version` shows it.
- **Restart / recreate:** `docker compose restart runner` or
  `docker compose up -d --force-recreate runner` — registration survives in
  the `runner-state` volume.
- **Upgrade:** bump `RUNNER_IMAGE_TAG` in `.env`, `docker compose pull &&
  docker compose up -d`. GitHub refuses old runner versions, so bump when the
  heartbeat warns rather than waiting for it to fail. Expect "A session for
  this runner already exists" for a minute or two after recreating; it
  reconnects on its own once GitHub drops the old session.
- **Remove:** repo → Settings → Actions → Runners → remove, or
  `gh api -X DELETE repos/lipas-liikuntapaikat/lipas/actions/runners/<id>`
  (the ids: `gh api repos/lipas-liikuntapaikat/lipas/actions/runners`); then
  `docker compose down -v` (the `-v` drops the registration state).
- **While the runner is down:** deploys queue for up to 24 h and run when it
  returns; for urgent fixes use the break-glass door
  (`cd webapp && bb deploy prod` over VPN).

## Deployed runners

| Host | RUNNER_NAME | RUNNER_LABELS | Targeted by |
|------|-------------|---------------|-------------|
| test.lipas.fi | `lipas-test-1` | `lipas-dev` | deploy-dev.yml, runner-heartbeat.yml |
| lipas-prod | `lipas-prod-1` | `lipas-prod` | deploy-prod.yml, runner-heartbeat.yml |

Both live at `/opt/lipas-runner`, provisioned exactly per the section above.
No other runner installations should exist on these hosts.
