#!/bin/sh
set -eu
cd "$(dirname "$0")"
export MSYS_NO_PATHCONV=1
source_dir=$(pwd -W 2>/dev/null || pwd)
if [ "${1:-}" = worker ]; then
    image=$(docker build -q -f ../worker/Dockerfile.test ../worker)
elif [ "${1:-}" = api ] || [ "${1:-}" = web ] || [ "${1:-}" = agent ] || [ "${1:-}" = agent-scenarios ]; then
    # Keep Maven diagnostics visible when BuildKit fails before test startup.
    mkdir -p ../api/target/maven-dependencies
    iidfile=../api/target/test-image-id-$1
    docker build --progress=plain --iidfile "$iidfile" \
        --build-context mavenrepo=../api/target/maven-dependencies -f ../api/Dockerfile.test ../api
    image=$(cat "$iidfile")
fi
mode=${1:-}
requested=$mode
if [ "$mode" = agent-scenarios ]; then mode=agent; fi
if [ "$mode" = agent ]; then
    test "${TW_AGENT_ACCEPTANCE:-}" = synthetic
    test -n "${TW_AGENT_URL:-}"
    test -n "${TW_AGENT_TOKEN:-}"
    mode=web
fi
if [ "$mode" = web ] || [ "$mode" = api ]; then
    worker=$(docker build -q -f ../worker/Dockerfile.test ../worker)
fi
if [ "$mode" = web ]; then
    set -- -p 127.0.0.1::8080
else
    set -- --network none
fi
db=$(docker run --rm -d "$@" --tmpfs /var/lib/postgresql \
    -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=tillweave \
    -e PGDATABASE=tillweave -v "$source_dir:/db:ro" \
    postgres@sha256:160c9d77c84f677c94b26bd4756374f9e5a482a2d225b727776e4d8ad864bf58 \
    -c listen_addresses=127.0.0.1)
trap 'docker stop -t 5 "$db" >/dev/null' EXIT
docker exec "$db" sh -ec '
    for i in $(seq 1 60); do
        if pg_isready -h 127.0.0.1 -U postgres -q; then break; fi
        sleep 1
    done
    psql -X -U postgres -f /db/bootstrap.sql
    sh /db/migrate.sh
    sh /db/migrate.sh
    for role in tw_api tw_worker; do
        psql -X -U "$role" -f /db/test/isolation.sql
    done
    psql -X -U tw_api -f /db/test/catalog.sql
    psql -X -U postgres -f /db/test/day_conflicts.sql
    psql -X -U tw_api -f /db/test/demo.sql
'
publish_demo() {
    docker run --rm --network "container:$db" \
        -v "$source_dir/../worker:/app/worker:ro" -v "$source_dir/../demo:/app/demo:ro" \
        -e PGHOST=127.0.0.1 -e PGDATABASE=tillweave -e PGUSER=tw_worker \
        --entrypoint python "$worker" -m demo.prepare "$@"
}
if [ "$mode" = web ] || [ "$mode" = api ]; then
    publish_demo partial
    if [ "$requested" = api ] || [ "$requested" = web ]; then
        docker run --rm --network "container:$db" \
            -v "$source_dir/../worker:/app/worker:ro" -v "$source_dir/test/daily.py:/app/daily.py:ro" \
            -e PGHOST=127.0.0.1 -e PGDATABASE=tillweave -e PGUSER=tw_worker \
            --entrypoint python "$worker" -m daily
    fi
fi
if [ "$mode" = worker ]; then
    docker run --rm --network "container:$db" \
        -v "$source_dir/../worker:/app/worker:ro" -v "$source_dir/../demo:/app/demo:ro" \
        -e PGHOST=127.0.0.1 -e PGDATABASE=tillweave -e PGUSER=tw_worker \
        "$image" worker.test_delivery worker.test_accounting worker.test_metrics \
        worker.test_publication worker.test_jobs worker.test_uploads
elif [ "$mode" = api ]; then
    docker run --rm --network "container:$db" \
        -e TW_TEST_CLUSTER=isolated -e TW_JDBC_URL=jdbc:postgresql://127.0.0.1/tillweave -e TW_API_PASSWORD= \
        "$image"
fi
if [ "$mode" = web ]; then
    TW_BROWSER_PASS=$(openssl rand -hex 24)
    export TW_BROWSER_PASS
    docker exec -e TW_BROWSER_PASS "$db" psql -X -U postgres -f /db/test/browser.sql
    if [ "$requested" = agent ] || [ "$requested" = agent-scenarios ]; then
        set -- -e TW_AGENT_TOKEN -e TW_AGENT_URL
        mode=agent
    else
        set --
    fi
    api=$(docker run --rm -d --network "container:$db" "$@" \
        -e TW_JDBC_URL=jdbc:postgresql://127.0.0.1/tillweave -e TW_API_PASSWORD= \
        --entrypoint java "$image" -jar target/api-0.1.0-SNAPSHOT.jar)
    trap 'docker stop -t 5 "$api" "$db" >/dev/null' EXIT
    if [ "$mode" = agent ]; then
        TW_API_ORIGIN="http://$(docker port "$db" 8080/tcp)"
        export TW_API_ORIGIN
        unset TW_AGENT_TOKEN TW_AGENT_URL
        if [ "$requested" = agent-scenarios ]; then
            publish_demo review --inquiry
            python -u ../agent/scenarios.py
            exit 0
        fi
        python -u ../agent/acceptance.py partial
        publish_demo complete --inquiry
        python -u ../agent/acceptance.py complete
        TW_TEST_DB=$db python -u ../agent/transitions.py
        exit 0
    fi
    consumer=$(docker run --rm -d --network "container:$db" \
        -v "$source_dir/../worker:/app/worker:ro" \
        -e PGHOST=127.0.0.1 -e PGDATABASE=tillweave -e PGUSER=tw_worker \
        --entrypoint python "$worker" -m worker.run)
    trap 'docker stop -t 5 "$consumer" "$api" "$db" >/dev/null' EXIT
    TW_API_ORIGIN="http://$(docker port "$db" 8080/tcp)"
    export TW_API_ORIGIN
    cd ../web
    npm test -- --grep-invert '补齐后|推进复盘|通知接手|@period'
    docker exec "$db" psql -X -U tw_api -f /db/test/assortment.sql
    publish_demo complete --inquiry
    # Actual API and Agent share only an ephemeral test token. Only the provider transport is replaced.
    test_agent=$(docker build -q "$source_dir/../agent")
    TW_AGENT_TOKEN=$(openssl rand -hex 32)
    export TW_AGENT_TOKEN
    stub=$(docker run --rm -d --network "container:$db" -e TW_AGENT_TOKEN \
        -v "$source_dir/test/browser_model.py:/app/agent/browser_model.py:ro" \
        --entrypoint python "$test_agent" -m agent.browser_model)
    trap 'docker stop -t 5 "$stub" "$consumer" "$api" "$db" >/dev/null' EXIT
    docker stop -t 5 "$api" >/dev/null
    api=$(docker run --rm -d --network "container:$db" \
        -e TW_AGENT_TOKEN -e TW_AGENT_URL=http://127.0.0.1:8000 \
        -e TW_JDBC_URL=jdbc:postgresql://127.0.0.1/tillweave -e TW_API_PASSWORD= \
        --entrypoint java "$image" -jar target/api-0.1.0-SNAPSHOT.jar)
    unset TW_AGENT_TOKEN
    TW_TEST_AGENT=$stub npm test -- --grep '补齐后|@period' --output=test-results/complete
    publish_demo complete --notices
    docker exec "$db" psql -X -U postgres -f /db/test/notices.sql
    npm test -- --grep 通知接手 --output=test-results/notices
    publish_demo next --notices
    npm test -- --grep '推进复盘次日' --output=test-results/next
    publish_demo review --notices
    npm test -- --grep '推进复盘下周' --output=test-results/review
fi
