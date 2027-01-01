# LIPAS Development Guide

## Architecture Overview

LIPAS runs as a containerized stack orchestrated by Docker Compose. The architecture follows a reverse-proxy pattern with specialized services.

```mermaid
graph TB
    subgraph "Reverse Proxy"
        proxy["proxy-local (nginx)<br/>:80 :443 :444 :8025 :8082"]
    end

    subgraph "Application"
        backend["backend<br/>:8091 :7888"]
        worker["worker<br/>(independent)"]
    end

    subgraph "Data Stores"
        postgres[(PostgreSQL<br/>:5432)]
        elasticsearch[(Elasticsearch<br/>:9200)]
    end

    subgraph "Spatial Services"
        mapproxy["mapproxy"]
        geoserver["geoserver<br/>:8888"]
        osrm["OSRM Routers<br/>:5001 :5002 :5003"]
    end

    subgraph "Observability"
        logstash["logstash<br/>:5000/udp"]
        kibana["kibana<br/>:5601"]
    end

    subgraph "Dev Utilities"
        mailhog["mailhog<br/>:8025"]
    end

    %% Proxy routes
    proxy -->|"/api/*"| backend
    proxy -->|"/mapproxy/*"| mapproxy
    proxy -->|"/geoserver/*"| geoserver
    proxy -->|"/kibana/*"| kibana
    proxy -->|":8025"| mailhog

    %% Backend connections
    backend --> postgres
    backend --> elasticsearch
    backend --> osrm
    backend -->|"sends email"| mailhog

    %% Worker connections (same as backend, but independent)
    worker --> postgres
    worker --> elasticsearch
    worker --> osrm

    %% Geoserver reads from postgres for WFS/WMS
    geoserver --> postgres

    %% Logging pipeline
    logstash -->|"stores logs"| elasticsearch
    kibana -->|"reads logs"| elasticsearch

    %% All containers send logs via GELF
    backend -.->|"GELF"| logstash
    proxy -.->|"GELF"| logstash
    geoserver -.->|"GELF"| logstash
```

### Container Roles

**Proxy Layer**
- `proxy-local` — Nginx reverse proxy for local development. Routes traffic to backend services and serves static files.

**Application**
- `backend` — Clojure web server (Jetty). Runs on host machine during development, in container for staging/production.
- `worker` — Background job processor. Not linked to proxy, runs independently for async tasks (PTV sync, analytics, etc.).

**Data Stores**
- `postgres` — PostgreSQL with PostGIS extension. Primary database.
- `elasticsearch` — Search index for sports facilities and analytics.

**Spatial Services**
- `mapproxy` — Caching tile proxy for background maps.
- `geoserver` — WFS/WMS services for GIS data access.
- `osrm-*` — Routing engines for car, bicycle, and foot travel distance calculations.

**Observability**
- `logstash` — Log aggregation (GELF input).
- `kibana` — Log visualization and dashboards.

**Development Utilities**
- `mailhog` — SMTP testing (captures emails at localhost:8025).
- `memgraph` — Optional graph database for code analysis.


## Prerequisites

- Docker and Docker Compose
- Java 21+ (Temurin recommended)
- Clojure CLI tools (`clj`)
- Node.js 16+ (for ClojureScript build)


## Local Development Setup

### 1. Environment Configuration

```bash
# Copy sample environment file
cp .env.sample.sh .env.sh

# Edit with your configuration
# Required: DB_PASSWORD, DB_SUPERUSER_PASSWORD, ADMIN_PASSWORD
# Optional services can use placeholder values initially
vim .env.sh

# Load environment (do this in each terminal session)
source .env.sh
```

### 2. Database Setup

You need either a production database dump or generated sample data.

**Option A: Import from production dump**
```bash
# Restore a pg_dump backup (coordinate with team for dump file)
docker compose up -d postgres
docker compose exec postgres pg_restore -U postgres -d lipas /path/to/dump.sql
```

**Option B: Generate sample data**
```bash
docker compose up -d postgres
docker compose run --rm backend-seed
```

### 3. Generate SSL Certificate

The proxy requires SSL certificates in `certs/server.key` and `certs/server.crt`.

For local development, generate a self-signed cert — see [certs/README.md](certs/README.md) for the one-liner.

### 4. Start Infrastructure Containers

```bash
# Start proxy and linked services (postgres, elasticsearch, mapproxy, etc.)
docker compose up -d proxy-local

# Verify containers are running
docker compose ps
```

The proxy listens on:
- `:80/:443` — Main web app
- `:8025` — MailHog web UI
- `:8082` — Legacy API test endpoint

### 5. OSRM Routing Data (Optional)

Routing features require OSRM data (~1GB download). See [osrm/README.md](osrm/README.md) for setup.

### 6. Start Development Environment

Shadow-cljs handles both ClojureScript compilation and the backend nREPL.

```bash
cd webapp

# Install Node dependencies (first time only)
npm install

# Start shadow-cljs - compiles ClojureScript and starts nREPL on port 7888
npx shadow-cljs watch app
```

### 7. Connect to REPL

Connect your editor to the nREPL at **port 7888**, then:

```clojure
;; Start the system (Jetty server, DB connections, etc.)
(user/reset)

;; First time only: run database migrations
(user/run-db-migrations!)

;; Set a password for the admin user
(user/reset-admin-password! "your-dev-password")

;; To switch to ClojureScript REPL (for frontend debugging)
(user/browser-repl)

;; To return to Clojure REPL
:cljs/quit
```

Access the app at `https://localhost` (uses self-signed cert).


## Development Workflow

### Daily Startup

```bash
# Terminal 1: Load env and start containers
source .env.sh
docker compose up -d proxy-local

# Terminal 2: Start shadow-cljs (provides both CLJS compilation and nREPL)
cd webapp && npx shadow-cljs watch app

# Editor: Connect to nREPL at port 7888, then run (user/reset)
```

### Code Changes

- **Clojure backend**: Eval changed forms in REPL, or `(user/reset)` to reload all namespaces
- **ClojureScript frontend**: Hot-reloaded automatically by shadow-cljs
- **Database schema**: Add migration in `resources/migrations/`, then `(user/run-db-migrations!)`
  The backend tests run it on a made-up old database and fail if it changes data without saying so,
  see [test/resources/old_data](webapp/test/resources/old_data/README.md)

### Useful REPL Functions

See `webapp/dev/user.clj` for all available utilities:

```clojure
(user/reset)                    ; Reload code and restart system
(user/db)                       ; Get database connection
(user/search)                   ; Get Elasticsearch client
(user/reindex-search!)          ; Rebuild search index
(user/reset-admin-password! "x"); Set admin password
(user/run-db-migrations!)       ; Apply pending migrations
(user/browser-repl)             ; Switch to ClojureScript REPL
(user/compile-cljs)             ; Compile ClojureScript (check for errors)
```


## Running Tests

```clojure
;; In REPL, after (user/reset)

;; Run a single test
(require 'lipas.backend.core-test :reload)
(clojure.test/run-tests 'lipas.backend.core-test)

;; Run single test var
(clojure.test/run-test lipas.backend.core-test/some-test)
```

Or via Babashka:

```bash
cd webapp

# Run tests in a namespace
bb test-ns lipas.backend.core-test

# Run a specific test var
bb test-var lipas.backend.core-test/some-test
```


### Browser tests

`webapp/test/browser` creates and edits sites in a real browser, on a desktop
and a phone-sized screen, and compares the stored data before and after. It
runs against `lipas.e2e.server`: the release build and the real backend on the
backend tests' own database and search indices, which it **empties** and fills
with made-up sites. So don't run it at the same time as the backend tests.

```bash
cd webapp
npm ci && npx playwright install chromium                          # first time only
clojure -M:frontend:dev -m shadow.cljs.devtools.cli release app    # after interface changes
clojure -M:dev -m lipas.e2e.server                                 # in its own terminal
npm run test:browser
```

What a save keeps and changes is decided in `lipas.ui.sports-sites.save`, which
is shared code so that the backend tests can cover it too.

## Linting and Formatting

Formatting is defined by `webapp/.cljfmt.edn`, linting by
`webapp/.clj-kondo/config.edn`. Both are enforced in CI, so the local tools must
match the pinned versions:

```bash
brew trust borkdude/brew          # the tap clj-kondo ships from
brew install borkdude/brew/clj-kondo   # 2026.07.24
brew install cljfmt                    # 0.16.5
```

Versions are pinned in the `lint` job of `.github/workflows/ci.yaml`; bump them
there and locally together.

```bash
cd webapp

bb fmt            # format everything (or pass specific files)
bb fmt-check      # check without writing
bb lint           # clj-kondo; errors fail
bb lint-strict    # clj-kondo; warnings fail too — what CI gates on
bb check          # fmt-check + lint-strict, what CI runs
bb clean-ns <f>   # remove unused requires (clojure-lsp) — see the warning below
```

Both tools resolve their config by walking **up** from the working directory,
and that config lives in `webapp/`. Run them from `webapp/`, or via these `bb`
tasks, which pin the directory themselves — invoked from the repository root the
raw binaries silently fall back to their own defaults and give a different
answer.

Enforcement runs at three points:

- **Claude Code hooks** (`.claude/settings.json`) format each edited file and
  report clj-kondo findings immediately. ~90 ms.
- **`.githooks/pre-commit`** checks staged Clojure files. Enabled by
  `setup-dev.sh`, or manually with `git config core.hooksPath .githooks`.
  Bypass with `git commit --no-verify`.
- **CI** runs `bb fmt-check` and `bb lint-strict`.

The repository is at **zero clj-kondo warnings**, and all three gates fail on
warnings as well as errors. Keeping it there is cheaper than getting there was.

If a finding is genuinely a false positive, silence it narrowly at the call site
with `#_{:clj-kondo/ignore [:linter-name]}` and a comment saying why the code is
correct. It is not a shortcut for a warning that is merely tedious to fix.

### `bb clean-ns` will delete requires you need

clojure-lsp's clean-ns removes any require clj-kondo considers unused, and
clj-kondo is wrong in two ways that matter here. Always review its diff.

1. **Aliases that collide with `cljs.core`.** Requiring
   `["@mui/material/Box$default" :as Box]` and using bare `[:> Box ...]` looks
   unused to clj-kondo, because it resolves the bare symbol to the real
   `cljs.core/Box` deftype. Remove the require and clj-kondo *still* reports
   zero warnings and the ClojureScript build *still* succeeds — the component
   is simply wrong in the browser. Confirmed colliding names: `Box`, `List`,
   `Symbol`, `Keyword`, `Delay`, `Atom`, `Var`, `Range`, `Cons`, `Empty`,
   `Reduced`, `Volatile`, `MultiFn`, `Namespace`, `Repeat`, `Iterate`, `Cycle`.
   `Set` and `Map` do not collide.

2. **Requires that exist only for load-time side effects** — re-frame handler
   registration, `defmethod` implementations, integrant `init-key` methods,
   proj4 projection registration. Nothing references them, so they read as
   unused; deleting one breaks the program at runtime with no compile error and
   no failing test.

In both cases restore the require with `#_{:clj-kondo/ignore [:unused-namespace]}`
and a comment. To tell a genuine false positive from genuinely dead code, check
whether the usage sits inside a `#_` discard or `(comment ...)` block — clj-kondo
skips those, so a require used only from dead code really is unused.

`git blame` skips the bulk cljfmt reformat via `.git-blame-ignore-revs`
(configured by `setup-dev.sh`).


## Container Reference

| Service       | Purpose              | Local Port          |
|---------------|----------------------|---------------------|
| proxy-local   | Nginx reverse proxy  | 80, 443, 8025, 8082 |
| postgres      | PostgreSQL + PostGIS | 5432                |
| elasticsearch | Search index         | 9200                |
| mapproxy      | Tile caching proxy   | (via nginx)         |
| geoserver     | WFS/WMS services     | 8888                |
| kibana        | Log visualization    | 5601 (via nginx)    |
| mailhog       | SMTP testing         | 8025                |
| osrm-car      | Car routing          | 5001                |
| osrm-bicycle  | Bicycle routing      | 5002                |
| osrm-foot     | Foot routing         | 5003                |


## Troubleshooting

**Container won't start**
```bash
docker compose logs <service-name>
```

**Backend can't connect to database**
- Verify `source .env.sh` was run in your terminal
- Check postgres container is running: `docker compose ps postgres`

**Search not working**
- Verify elasticsearch is running: `curl localhost:9200`
- Rebuild index: `(user/reindex-search!)` in REPL

**ClojureScript changes not appearing**
- Check shadow-cljs console for compilation errors
- Hard refresh browser (Cmd+Shift+R)

**REPL won't connect**
- Ensure `npx shadow-cljs watch app` is running
- nREPL port is 7888


## Additional Resources

- [webapp/CLAUDE.md](webapp/CLAUDE.md) — Detailed development guide (REPL usage, testing patterns)
- [webapp/dev/user.clj](webapp/dev/user.clj) — All REPL utility functions
- [docs/](docs/) — API documentation
