"""Race the model with cancellation and revocation in db/test.sh's ephemeral cluster."""
import json
import os
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from uuid import UUID

from acceptance import FIRST, SECOND, Session, verify, wait_for_api


def sql(statement):
    result = subprocess.run(["docker", "exec", os.environ["TW_TEST_DB"], "psql", "-XAtq",
                             "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-c", statement],
                            check=True, capture_output=True, text=True)
    return result.stdout.strip()


def wait_running(identifier):
    for _ in range(30):
        if sql(f"select 1 from tw.inquiry_run where inquiry_id='{identifier}' and result is null") == "1":
            return
        time.sleep(.1)
    raise AssertionError("No active investigation")


def main():
    if not __debug__ or os.environ.get("TW_AGENT_ACCEPTANCE") != "synthetic":
        raise SystemExit("Requires isolated synthetic fixtures and assertions")
    mounts = subprocess.check_output(["docker", "inspect", "--format", "{{json .HostConfig.Tmpfs}}",
                                      os.environ["TW_TEST_DB"]], text=True)
    if "/var/lib/postgresql" not in (json.loads(mounts) or {}):
        raise SystemExit("Expected an ephemeral test database")
    wait_for_api()
    manager, viewer = Session("captain"), Session("viewer")
    assert sql(f"select count(*) from tw.tenant where tenant_id in ('{FIRST}','{SECOND}')") == "2"
    assert sql("select count(*) from tw.handling") == "0"
    assert sql("select count(*) from tw.inquiry_run where result is null") == "0"
    # Reuse an actual answer to test the history, subsequent access and the next turn.
    path, inquiry = manager.open(manager.stores["A"])
    first = manager.ask("revoke-setup", path, inquiry, "shortage")
    verify(first, "A")
    assert sql(f"""update tw.member set active=false where tenant_id='{FIRST}'
        and account_id=(select account_id from tw.account where login='captain') returning 1""") == "1"
    assert manager.http.get(path+"/answer").status_code == 403
    assert manager.http.get(path+"/evidence/transactions").status_code == 403
    manager.post(manager.base+"/inquiries", 403, json={"previous": first["id"], "trace": str(UUID(int=0))})
    print("TEST revoked follow-up blocked")
    with ThreadPoolExecutor(max_workers=1) as pool:
        path, inquiry = viewer.open(viewer.stores["A"])
        task = pool.submit(viewer.post, path+"/answer", json={"question": "shortage"})
        wait_running(UUID(inquiry["id"]))
        viewer.post(path+"/answer/cancel", 204, data={})
        result = task.result()
        assert result["trace"]["status"] == "cancelled"
        assert not result["trace"]["refs"] and result["trace"]["requests"] <= 1
        print('TEST cancel', json.dumps(result['trace']))
        path, inquiry = viewer.open(viewer.stores["A"])
        task = pool.submit(viewer.post, path+"/answer", 403, json={"question": "explain"})
        identifier = UUID(inquiry["id"])
        wait_running(identifier)
        assert sql(f"update tw.tenant set active=false where tenant_id='{FIRST}' returning 1") == "1"
        task.result()
        assert viewer.http.get(path+"/answer").status_code == 403
        status = sql(f"select result->>'status' from tw.inquiry_run where inquiry_id='{identifier}'")
        assert status == "access_or_version_changed"
        print("TEST disabled tenant blocked", sql(f"select result from tw.inquiry_run where inquiry_id='{identifier}'"))
    assert sql("select count(*) from tw.handling") == "0"


if __name__ == "__main__":
    main()
