package io.tillweave;

import io.tillweave.identity.PlatformSetup;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionTest {
    @LocalServerPort int port;
    @Autowired BCryptPasswordEncoder encoder;
    final CookieManager cookies = new CookieManager();
    final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
    final String password = UUID.randomUUID().toString();

    HttpResponse<String> send(String path, String body, String token) throws Exception {
        return send(client,path,body,token);
    }

    HttpResponse<String> send(HttpClient client, String path, String body, String token) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path))
            .timeout(Duration.ofSeconds(10));
        if (body != null) {
            builder.header("Content-Type", body.startsWith("{") ? "application/json" : "application/x-www-form-urlencoded")
                   .POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (token != null) {
            builder.header("X-CSRF-TOKEN", token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    String csrf() throws Exception {
        return csrf(client);
    }

    String csrf(HttpClient client) throws Exception {
        var result = send(client,"csrf", null, null);
        assertEquals(200, result.statusCode());
        return new JsonMapper().readTree(result.body()).get("token").asString();
    }

    String cookie() {
        return cookies.getCookieStore().getCookies().getFirst().getValue();
    }

    private HttpResponse<String> upload(String path, String filename) throws Exception {
        String form = "--test-boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\""
            +filename+"\"\r\nContent-Type: application/json\r\n\r\n{}\r\n--test-boundary--\r\n";
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/"+path))
            .header("Content-Type","multipart/form-data; boundary=test-boundary")
            .header("X-CSRF-TOKEN",csrf())
            .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        return client.send(req,HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void auditIsSeparateAndTenantScoped() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "a0000000-0000-0000-0000-000000000001";
        String tenant = "companies/"+company;
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values ('observer',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.executeUpdate();
            seed.executeUpdate("""
                insert into tw.member(tenant_id,account_id,role)
                select tenant_id,account_id,'AUDITOR' from tw.tenant cross join tw.account
                where login='observer' and name='甲企业'
                """);
            seed.executeUpdate("""
                insert into tw.audit(tenant_id,actor_id,action,target,request_id,happened_at)
                select tenant_id,account_id,'EXAMPLE',tenant_id,gen_random_uuid(),'2026-12-08T13:00:00Z'
                from tw.tenant cross join tw.account cross join generate_series(1,22)
                where login='observer' and name in ('甲企业','乙企业')
                """);
            assertEquals(204,send("login","username=observer&password="+password,csrf()).statusCode());
            assertEquals(200,send("session/companies/"+company,"",csrf()).statusCode());
            assertEquals(403,send(tenant+"/overview",null,null).statusCode());
            assertEquals(403,send(tenant+"/periods?period=DAY",null,null).statusCode());
            assertEquals(403,send(tenant+"/overview/windows",null,null).statusCode());
            assertEquals(403,send(tenant+"/uploads?store="+UUID.randomUUID(),null,null).statusCode());
            String path = tenant+"/audit?action=EXAMPLE";
            var page = json.readTree(send(path,null,null).body());
            assertEquals(21,page.size());
            var last = page.get(19);
            assertEquals(company,last.get("target").asString());
            var more = json.readTree(send(path+"&before="+last.get("time").asString()
                +"&cursor="+last.get("id").asString(),null,null).body());
            assertEquals(2,more.size());
            assertEquals(page.get(20),more.get(0));
            assertEquals(1,json.readTree(send(path+"&trace="+last.get("request").asString(),null,null).body()).size());
            assertTrue(json.readTree(send(path+"&target=b0000000-0000-0000-0000-000000000002",null,null).body()).isEmpty());
            assertTrue(json.readTree(send(path+"&end=2026-12-08T13:00:00Z",null,null).body()).isEmpty());
            assertEquals(400,send(path+"&cursor="+UUID.randomUUID(),null,null).statusCode());
        }
    }

    private void noticeTenantSwitch(String company, String unread) throws Exception {
        var json = new JsonMapper();
        var item = json.readTree(unread).get("items").get(0);
        var store = item.get("store");
        assertEquals("A",store.get("code").asString());
        assertTrue(item.get("readAt").isNull());
        var alert = item.get("alert").get("id").asString();
        var read = "/notices/"+alert+"/"+item.get("version").asInt()+"/assigned/read?requestId="+UUID.randomUUID();
        var evidence = "/declines/"+alert+"/evidence";
        String other = "b0000000-0000-0000-0000-000000000002";
        String first = "companies/"+company, second = "companies/"+other;
        // Keep the first tab's CSRF token and request intact while the same session switches companies.
        String token = csrf();
        assertEquals(200,send("session/companies/"+other,"",token).statusCode());
        assertEquals(403,send(first+"/notices",null,null).statusCode());
        assertEquals(403,send(first+read,"",token).statusCode());
        assertEquals(403,send(first+evidence,null,null).statusCode());

        var list = send(second+"/notices",null,null);
        assertEquals(200,list.statusCode());
        var page = json.readTree(list.body());
        assertEquals(1,page.get("authorized").size());
        var sameCode = page.get("authorized").get(0);
        assertEquals("A",sameCode.get("code").asString());
        assertNotEquals(store.get("id"),sameCode.get("id"));
        assertTrue(page.get("items").isEmpty());
        assertEquals(0,page.get("unread").asInt());
        assertEquals(404,send(second+read,"",token).statusCode());
        assertEquals(404,send(second+evidence,null,null).statusCode());
        assertEquals(list.body(),send(second+"/notices",null,null).body());

        assertEquals(200,send("session/companies/"+company,"",token).statusCode());
        assertEquals(unread,send(first+"/notices",null,null).body());
        assertEquals(200,send(first+evidence,null,null).statusCode());
        assertEquals(200,send(first+read,"",token).statusCode());
        assertEquals(0,json.readTree(send(first+"/notices",null,null).body()).get("unread").asInt());
    }

    private String transferredNotices(HttpClient hq, java.sql.Connection db, String hqId, String notices,
                                      String id, String path) throws Exception {
        var json = new JsonMapper();
        var gate = new java.util.concurrent.CyclicBarrier(2);
        assertTrue(json.readTree(send(notices,null,null).body()).get("items").isEmpty());
        var refreshed = send(hq,notices,null,null).body();
        assertEquals(refreshed,send(hq,notices,null,null).body());
        var reminders = json.readTree(refreshed);
        assertEquals(2,reminders.get("unread").asInt());
        assertEquals(2,reminders.get("items").size());
        assertEquals("assigned",reminders.get("items").get(0).get("kind").asString());
        assertEquals("overdue",reminders.get("items").get(1).get("kind").asString());
        assertFalse(refreshed.contains("交班"));
        assertFalse(refreshed.contains("核实"));
        String due = notices+"/"+id+"/3/overdue/read?requestId="+UUID.randomUUID();
        assertEquals(404,send(due,"",csrf()).statusCode());
        var before = send(hq,path,null,null).body();
        var readToken = csrf(hq);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                return send(hq,due,"",readToken); });
            var b = pool.submit(() -> { gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                return send(hq,due,"",readToken); });
            assertEquals(200,a.get().statusCode());
            assertEquals(a.get().body(),b.get().body());
            var read = json.readTree(a.get().body()).get("readAt");
            assertFalse(read.isNull());
            var after = json.readTree(send(hq,notices,null,null).body());
            assertEquals(1,after.get("unread").asInt());
            assertEquals(read,after.get("items").get(1).get("readAt"));
        }
        assertEquals(409,send(hq,due.replace("/overdue/","/assigned/"),"",csrf(hq)).statusCode());
        assertEquals(before,send(hq,path,null,null).body());
        try (var grant = db.prepareStatement("update tw.member set can_handle=? where account_id=?");
             var store = db.prepareStatement("""
                 update tw.store set active=? where store_id in (select store_id from tw.decline where alert_id=?)
                 """)) {
            grant.setObject(2,UUID.fromString(hqId));
            grant.setBoolean(1,false);
            assertEquals(1,grant.executeUpdate());
            assertEquals(403,send(hq,due,"",csrf(hq)).statusCode());
            assertEquals(403,send(hq,notices,null,null).statusCode());
            grant.setBoolean(1,true);
            assertEquals(1,grant.executeUpdate());
            store.setObject(2,UUID.fromString(id));
            store.setBoolean(1,false);
            assertEquals(1,store.executeUpdate());
            assertEquals(404,send(hq,due,"",csrf(hq)).statusCode());
            assertEquals(0,json.readTree(send(hq,notices,null,null).body()).get("unread").asInt());
            store.setBoolean(1,true);
            assertEquals(1,store.executeUpdate());
            assertEquals(1,json.readTree(send(hq,notices,null,null).body()).get("unread").asInt());
        }
        return due;
    }

    @Test
    void manualHandling() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "a0000000-0000-0000-0000-000000000001";
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values ('triage',?),('captain',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.setString(2,encoder.encode(password));
            add.executeUpdate();
            seed.executeUpdate("""
                insert into tw.member(tenant_id,account_id,role,can_assign)
                select tenant_id,account_id,case login when 'triage' then 'HQ' else 'MANAGER' end,login='triage'
                from tw.tenant cross join tw.account
                where (login in ('triage','captain') and name='甲企业') or (login='captain' and name='乙企业')
                """);
            seed.executeUpdate("""
                insert into tw.store_grant select tenant_id,account_id,store_id
                from tw.store join tw.member using(tenant_id) join tw.account using(account_id)
                where code='A' and login in ('triage','captain')
                """);
            String select = "session/companies/"+company;
            assertEquals(204,send("login","username=captain&password="+password,csrf()).statusCode());
            assertEquals(200,send(select,"",csrf()).statusCode());
            var hq = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(204,send(hq,"login","username=triage&password="+password,csrf(hq)).statusCode());
            assertEquals(200,send(hq,select,"",csrf(hq)).statusCode());
            String root = "companies/"+company;
            var report = json.readTree(send(root+"/overview",null,null).body());
            var alert = report.get("rows").get(0).get("alert");
            String path = root+"/declines/"+alert.get("id").asString()+"/handling";
            String tasks = root+"/declines/tasks?day=2026-12-08";
            String id = alert.get("id").asString();
            assertEquals(200,send(tasks,null,null).statusCode());
            assertTrue(send(tasks+"&owner=*&status=OPEN",null,null).body().contains(id));
            assertFalse(send(tasks+"&page=1",null,null).body().contains(id));
            assertEquals(404,send(tasks+"&store="+UUID.randomUUID(),null,null).statusCode());
            assertEquals(400,send(tasks+"&page=-1",null,null).statusCode());
            assertEquals(403,send(root+"/audit",null,null).statusCode());
            var timeline = json.readTree(send(path,null,null).body());
            String actor = timeline.get("actor").asString();
            assertTrue(timeline.get("canHandle").asBoolean());
            assertFalse(timeline.get("canAssign").asBoolean());
            assertTrue(timeline.get("handlers").isEmpty());
            assertTrue(send(hq,path,null,null).body().contains("captain"));
            String assignment = """
                {"request":"%s","evidence":1,"version":0,"operation":"ASSIGN","owner":"%s","note":""}
                """.formatted(UUID.randomUUID(),actor);
            var hqId = json.readTree(send(hq,path,null,null).body()).get("actor").asString();
            var deadline = "2099-02-26T21:00:00+08:00";
            var scheduled = assignment.replace("}",",\"deadlineAction\":\"SET\",\"deadline\":\""+deadline+"\"}");
            assertEquals(400,send(hq,path,scheduled.replace("2099-02-26T","2001-02-26T"),csrf(hq)).statusCode());
            assertEquals(400,send(hq,path,scheduled.replace("SET","KEEP"),csrf(hq)).statusCode());
            assertEquals(403,send(path,assignment,csrf()).statusCode());
            assertEquals(404,send(hq,path,assignment.replace(actor,UUID.randomUUID().toString()),csrf(hq)).statusCode());
            assertEquals(200,send(hq,path,scheduled,csrf(hq)).statusCode());
            assertEquals(200,send(hq,path,scheduled,csrf(hq)).statusCode());
            assertEquals(409,send(hq,path,assignment,csrf(hq)).statusCode());
            assertTrue(send(tasks,null,null).body().contains("2099-02-26T13:00:00Z"));
            String notices = root+"/notices";
            var assigned = send(notices,null,null);
            assertEquals(200,assigned.statusCode());
            assertEquals(1,json.readTree(assigned.body()).get("unread").asInt());
            assertEquals("assigned",json.readTree(assigned.body()).get("items").get(0).get("kind").asString());
            assertEquals(403,send(hq,notices,null,null).statusCode());
            assertEquals(400,send(notices+"?page=-1",null,null).statusCode());
            assertTrue(json.readTree(send(notices+"?page=1",null,null).body()).get("items").isEmpty());
            noticeTenantSwitch(company,assigned.body());
            assertTrue(send(hq,tasks+"&owner=captain",null,null).body().contains(id));
            assertFalse(send(tasks+"&owner=*",null,null).body().contains(id));
            String confirm = """
                {"request":"%s","evidence":1,"version":1,"operation":"CONFIRM","owner":"%s","note":"核实"}
                """;
            var first = confirm.formatted(UUID.randomUUID(),actor);
            var second = confirm.formatted(UUID.randomUUID(),actor);
            assertEquals(409,send(path,first.replace("\"evidence\":1","\"evidence\":2"),csrf()).statusCode());
            assertEquals(400,send(path,first.replace("CONFIRM","RESOLVE"),csrf()).statusCode());
            assertEquals(400,send(path,first.replace("CONFIRM","DISMISS").replace("核实"," "),csrf()).statusCode());
            var token = csrf();
            var gate = new java.util.concurrent.CyclicBarrier(2);
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> { gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return send(path,first,token).statusCode(); });
                var b = pool.submit(() -> { gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return send(path,second,token).statusCode(); });
                assertEquals(java.util.Set.of(200,409),java.util.Set.of(a.get(),b.get()));
                var winner = a.get()==200 ? first : second;
                assertEquals(200,send(path,winner,csrf()).statusCode());
                assertEquals(409,send(path,winner.replace("核实","替换"),csrf()).statusCode());
            }
            seed.executeUpdate("""
                update tw.handling set deadline='2026-01-01T00:00:00Z' where version=2 and owner_id=(select account_id from tw.account where login='captain');
                update tw.member set active=false where tenant_id='a0000000-0000-0000-0000-000000000001'
                and account_id=(select account_id from tw.account where login='captain');
                update tw.member set can_handle=true where account_id=(select account_id from tw.account where login='triage')
                """);
            assertEquals(403,send(tasks,null,null).statusCode());
            assertEquals(403,send(notices,null,null).statusCode());
            String queue = send(hq,tasks,null,null).body();
            assertTrue(queue.contains("\"overdue\":true"));
            assertTrue(queue.contains("\"needsAssignment\":true"));
            var reassign = """
                {"request":"%s","evidence":1,"version":%d,"operation":"ASSIGN","owner":"%s","note":"交班"}
                """;
            String transfer = reassign.formatted(UUID.randomUUID(),2,hqId);
            assertEquals(400,send(hq,path,transfer.replace("交班",""),csrf(hq)).statusCode());
            assertEquals(200,send(hq,path,transfer,csrf(hq)).statusCode());
            var moved = json.readTree(send(hq,path,null,null).body()).get("entries").get(0);
            assertEquals("CONFIRMED",moved.get("status").asString());
            assertEquals(actor,moved.get("priorOwner").asString());
            assertEquals("2026-01-01T00:00:00Z",moved.get("deadline").asString());
            assertTrue(send(hq,tasks,null,null).body().contains("\"overdue\":true"));
            seed.executeUpdate("""
                update tw.member set active=true where tenant_id='a0000000-0000-0000-0000-000000000001'
                and account_id=(select account_id from tw.account where login='captain')
                """);
            String due = transferredNotices(hq,db,hqId,notices,id,path);
            assertEquals(200,send(hq,path,reassign.formatted(UUID.randomUUID(),3,actor),csrf(hq)).statusCode());
            assertEquals(404,send(hq,due,"",csrf(hq)).statusCode());
            assertEquals(200,send(hq,path,reassign.formatted(UUID.randomUUID(),4,hqId),csrf(hq)).statusCode());
            var returned = json.readTree(send(hq,notices,null,null).body());
            assertEquals(1,returned.get("unread").asInt());
            assertEquals(5,returned.get("items").get(0).get("version").asInt());
            assertEquals(3,returned.get("items").get(1).get("version").asInt());
            assertFalse(returned.get("items").get(1).get("readAt").isNull());
            String reschedule = reassign.formatted(UUID.randomUUID(),5,hqId)
                .replace("}",",\"deadlineAction\":\"SET\",\"deadline\":\""+deadline+"\"}");
            assertEquals(200,send(hq,path,reschedule,csrf(hq)).statusCode());
            assertEquals(404,send(hq,due,"",csrf(hq)).statusCode());
            var remaining = json.readTree(send(hq,notices,null,null).body()).get("items");
            assertEquals(1,remaining.size());
            assertEquals("assigned",remaining.get(0).get("kind").asString());
            assertEquals(5,remaining.get(0).get("version").asInt());
            // Advance the new deadline without sleeping or changing the host clock.
            try (var elapsed = db.prepareStatement("""
                update tw.handling set deadline='2026-02-01T00:00:00Z' where version=6 and alert_id=?
                """)) {
                elapsed.setObject(1,UUID.fromString(id));
                assertEquals(1,elapsed.executeUpdate());
            }
            var changed = json.readTree(send(hq,notices,null,null).body());
            assertEquals(2,changed.get("unread").asInt());
            assertEquals("overdue",changed.get("items").get(1).get("kind").asString());
            assertEquals(6,changed.get("items").get(1).get("version").asInt());
            assertEquals(404,send(hq,due,"",csrf(hq)).statusCode());
            String back = reassign.formatted(UUID.randomUUID(),6,actor).replace("}",",\"deadlineAction\":\"CLEAR\"}");
            assertEquals(200,send(hq,path,back,csrf(hq)).statusCode());
            assertTrue(json.readTree(send(hq,notices,null,null).body()).get("items").isEmpty());
            assertTrue(json.readTree(send(path,null,null).body()).get("entries").get(0).get("deadline").isNull());
            String resolve = """
                {"request":"%s","evidence":1,"version":7,"operation":"RESOLVE","owner":"%s",
                 "note":"补货","effectiveAt":"2026-12-08T21:00:00+08:00"}
                """.formatted(UUID.randomUUID(),actor);
            var next = reassign.formatted(UUID.randomUUID(),7,hqId);
            String current = csrf(), other = csrf(hq);
            int version;
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> { gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return send(path,resolve,current).statusCode(); });
                var b = pool.submit(() -> { gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return send(hq,path,next,other).statusCode(); });
                assertEquals(java.util.Set.of(200,409),java.util.Set.of(a.get(),b.get()));
                if (a.get()==200) {
                    assertEquals(200,send(path,resolve,csrf()).statusCode());
                    version=8;
                } else {
                    assertEquals(200,send(hq,path,resolve.replace(actor,hqId)
                        .replace("\"version\":7","\"version\":8"),csrf(hq)).statusCode());
                    version=9;
                }
            }
            assertFalse(send(tasks,null,null).body().contains(id));
            assertTrue(json.readTree(send(hq,notices,null,null).body()).get("items").isEmpty());
            assertTrue(json.readTree(send(notices,null,null).body()).get("items").isEmpty());
            assertFalse(send(tasks+"&bucket=review",null,null).body().contains(id));
            var entries = json.readTree(send(hq,path,null,null).body()).get("entries");
            assertEquals(version,entries.size());
            assertEquals("RESOLVED",entries.get(0).get("status").asString());
            assertEquals("补货",entries.get(0).get("note").asString());
            String review = path.replace("/handling","/review?version="+version+"&revision=1");
            var observation = json.readTree(send(hq,review,null,null).body());
            assertEquals("1260.00",observation.get("originalNet").asString());
            assertEquals("waiting",observation.get("nextDay").get("state").asString());
            assertTrue(observation.get("firstComplete").isNull());
            assertEquals(409,send(review.replace("version="+version,"version=2"),null,null).statusCode());
            assertEquals(409,send(review.replace("revision=1","revision=2"),null,null).statusCode());
            // Simulate an early publication halfway through the D+1 observation in an isolated source.
            var early = UUID.randomUUID();
            try (var fixture = db.prepareStatement("""
                with original as (select * from tw.latest_decline where alert_id=?),
                sample as (
                    insert into tw.decline(tenant_id,alert_id,store_id,source,starts_at,ends_at)
                    select tenant_id,?,store_id,'early',statement_timestamp()-interval '25 hours',
                           statement_timestamp()-interval '23 hours' from original returning *
                ), evidence as (
                    insert into tw.decline_evidence(tenant_id,alert_id,revision,current_id,baseline_id,effective_on,conclusion)
                    select s.tenant_id,s.alert_id,1,o.current_id,o.baseline_id,o.effective_on,'active'
                    from sample s cross join original o returning *
                ), action as (
                    insert into tw.handling(tenant_id,alert_id,version,evidence,actor_id,request_id,operation,status,
                                            owner_id,note,effective_at)
                    select tenant_id,alert_id,1,1,?,gen_random_uuid(),'RESOLVE','RESOLVED',?,'核实',
                           statement_timestamp()-interval '22 hours' from evidence
                )
                insert into tw.metric_version(tenant_id,store_id,source,starts_at,ends_at,definition,generation,result)
                select s.tenant_id,s.store_id,s.source,s.starts_at+offset_time,s.ends_at+offset_time,
                       m.definition,m.generation,m.result
                from sample s cross join original o join tw.metric_version m on m.version_id=o.current_id
                cross join (values (interval '24 hours'),(interval '168 hours')) as offsets(offset_time)
                """)) {
                fixture.setObject(1,UUID.fromString(id));
                fixture.setObject(2,early);
                fixture.setObject(3,UUID.fromString(hqId));
                fixture.setObject(4,UUID.fromString(hqId));
                assertEquals(2,fixture.executeUpdate());
            }
            var unfinished = json.readTree(send(hq,root+"/declines/"+early+"/review?version=1&revision=1",null,null).body());
            for (var key : java.util.List.of("nextDay","nextWeek")) {
                assertEquals("waiting",unfinished.get(key).get("state").asString());
                assertTrue(unfinished.get(key).get("net").isNull());
                assertTrue(unfinished.get(key).get("version").isNull());
            }
            assertTrue(unfinished.get("firstComplete").isNull());
            assertTrue(json.readTree(send(hq,notices,null,null).body()).get("items").isEmpty());
            var audits = seed.executeQuery("select count(*) from tw.audit where action='DECLINE_CONFIRM'");
            assertTrue(audits.next());
            assertEquals(1,audits.getInt(1));
            seed.executeUpdate("""
                update tw.member set active=false where tenant_id='a0000000-0000-0000-0000-000000000001'
                and account_id=(select account_id from tw.account where login='captain')
                """);
            assertEquals(403,send(path,resolve,csrf()).statusCode());
            assertEquals(403,send(review,null,null).statusCode());
            assertEquals(403,send(tasks,null,null).statusCode());
        }
    }

    @Test
    void scheduleRequiresExplicitGrantAndLatestRule() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "a0000000-0000-0000-0000-000000000001";
        String path = "companies/"+company+"/decline-rules";
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values ('planner',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.executeUpdate();
            seed.executeUpdate("""
                insert into tw.member(tenant_id,account_id,role,can_configure_rules)
                select tenant_id,account_id,'DATA',true from tw.tenant cross join tw.account
                where login='planner' and name='甲企业'
                """);
            assertEquals(204,send("login","username=planner&password="+password,csrf()).statusCode());
            var context = json.readTree(send("session/companies/"+company,"",csrf()).body());
            assertTrue(context.get("canConfigureRules").asBoolean());
            assertFalse(context.get("canImport").asBoolean());
            var schedule = json.readTree(send(path,null,null).body());
            var rule = schedule.get("rules").get(0);
            assertEquals(2000,rule.get("dropBps").asInt());
            String form = "previous="+rule.get("id").asString()+"&minOrders=25&dropBps=1550&effectiveOn=";
            String change = form+schedule.get("earliest").asString();
            assertEquals(409,send(path,form+"2026-12-08",csrf()).statusCode());
            assertEquals(400,send(path,change.replace("1550&","0&"),csrf()).statusCode());
            assertEquals(403,send(path,change,null).statusCode());
            var created = send(path,change,csrf());
            assertEquals(201,created.statusCode(),created.body());
            assertEquals(1550,json.readTree(created.body()).get("rules").get(0).get("dropBps").asInt());
            assertEquals(409,send(path,change,csrf()).statusCode());
            assertEquals(403,send(path.replace(company,UUID.randomUUID().toString()),null,null).statusCode());
            seed.executeUpdate("update tw.member set can_configure_rules=false where role='DATA'");
            assertEquals(403,send(path,change,csrf()).statusCode());
        }
    }

    @Test
    void publishDailyTargets() throws Exception {
        assertEquals("isolated",System.getenv("TW_TEST_CLUSTER"));
        var company = UUID.fromString("c0000000-0000-0000-0000-000000000003");
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"),"tw_migrate","");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values('publisher',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.executeUpdate();
            try (var setup = db.prepareStatement("""
                    with publisher as (
                        insert into tw.member(tenant_id,account_id,role,can_publish_targets)
                        select ?,account_id,'HQ',true from tw.account where login='publisher'
                        returning tenant_id,account_id
                    )
                    insert into tw.store_grant select tenant_id,account_id,store_id
                    from tw.store join publisher using(tenant_id)
                    """)) {
                setup.setObject(1,company);
                assertEquals(2,setup.executeUpdate());
            }
            assertEquals(204,send("login","username=publisher&password="+password,csrf()).statusCode());
            var scope = json.readTree(send("session/companies/"+company,"",csrf()).body());
            assertTrue(scope.get("canPublishTargets").asBoolean());
            var first = scope.get("stores").get(0).get("id").asString();
            var second = scope.get("stores").get(1).get("id").asString();
            String root = "companies/"+company+"/targets";
            var token = csrf();
            String selection = """
                {"stores":["%s","%s"],"start":"2099-01-01","end":"2099-01-05"}
                """.formatted(first,second);
            String view = root+"/plan";
            var result = send(view,selection,token);
            assertEquals(200,result.statusCode());
            var plan = json.readTree(result.body());
            assertEquals(10,plan.get("cells").size());
            assertEquals("closed",plan.get("cells").get(3).get("status").asString());
            assertEquals("unknown_calendar",plan.get("cells").get(4).get("status").asString());
            assertEquals("before_start",plan.get("cells").get(5).get("status").asString());
            assertEquals(404,send(view,selection.replace(second,UUID.randomUUID().toString()),token).statusCode());
            assertEquals(400,send(view,selection.replace("2099-01-05","2101-01-01"),token).statusCode());
            var post = root+"?requestId=";
            var original = post+UUID.randomUUID();
            String batch = """
                {"reason":"开店计划","cells":[
                  {"store":"%s","day":"2099-01-02","revision":0,"amount":"100.01"},
                  {"store":"%s","day":"2099-01-03","revision":0,"amount":"200"}]}
                """.formatted(first,second);
            for (var bad : java.util.List.of("0","-1","0.001","1e2","92233720368547758.08","")) {
                assertEquals(400,send(original,batch.replace("100.01",bad),token).statusCode());
            }
            assertEquals(400,send(original,batch.replace(second,first).replace("2099-01-03","2099-01-02"),token).statusCode());
            assertEquals(404,send(original,batch.replace(second,UUID.randomUUID().toString()),token).statusCode());
            for (var date : java.util.List.of("2099-01-01","2099-01-04","2099-01-05")) {
                assertEquals(409,send(original,batch.replace("2099-01-03",date),token).statusCode());
            }
            assertEquals(409,send(original,batch.replace("2099-01-02",plan.get("today").asString()),token).statusCode());
            assertEquals(plan,json.readTree(send(view,selection,token).body()));
            var accepted = send(original,batch,token);
            assertEquals(201,accepted.statusCode(),accepted.body());
            assertEquals(2,json.readTree(accepted.body()).get("count").asInt());
            assertEquals(accepted.body(),send(original,batch,token).body());
            assertEquals(409,send(original,batch.replace("\"amount\":\"200\"","\"amount\":\"210\""),token).statusCode());
            var next = batch.replace(":0",":1").replace("100.01","101.02").replace("开店计划","修订");
            assertEquals(409,send(post+UUID.randomUUID(),next.replaceFirst(":1",":0"),token).statusCode());
            var published = json.readTree(send(view,selection,token).body());
            assertEquals("100.01",published.get("cells").get(1).get("amount").asString());
            assertEquals(1,published.get("cells").get(7).get("revision").asInt());

            // Advance only the second row's database timestamp to midnight in this isolated fixture.
            seed.executeUpdate("""
                create function tw.test_midnight() returns trigger language plpgsql as $$
                begin
                    new.published_at = new.business_date::timestamp at time zone 'Asia/Shanghai';
                    return new;
                end $$;
                create trigger cross_midnight before insert on tw.daily_target for each row
                when (new.reason='跨日校验' and new.business_date='2099-01-03')
                execute function tw.test_midnight()
                """);
            String crossing = next.replace(second,first).replace("修订","跨日校验")
                .replace("\"revision\":1,\"amount\":\"200\"", "\"revision\":0,\"amount\":\"200\"");
            assertEquals(409,send(post+UUID.randomUUID(),crossing,token).statusCode());
            assertEquals(published,json.readTree(send(view,selection,token).body()));
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var a = pool.submit(() -> send(post+UUID.randomUUID(),next,token).statusCode());
                var b = pool.submit(() -> send(post+UUID.randomUUID(),next,token).statusCode());
                assertEquals(java.util.List.of(201,409),java.util.stream.Stream.of(a.get(),b.get()).sorted().toList());
            }
            String history = root+"/"+first+"/2099-01-02";
            var versions = json.readTree(send(history,null,null).body()).get("versions");
            assertEquals(2,versions.size());
            assertEquals("修订",versions.get(0).get("reason").asString());
            assertEquals("publisher",versions.get(1).get("login").asString());
            assertEquals("100.01",versions.get(1).get("amount").asString());
            try (var count = seed.executeQuery("select count(*) from tw.audit where action='TARGETS_PUBLISHED'")) {
                assertTrue(count.next());
                assertEquals(2,count.getInt(1));
            }
            try (var close = db.prepareStatement("""
                    insert into tw.store_calendar select tenant_id,store_id,business_date,2,region_id,'{}'
                    from tw.store_calendar where tenant_id=? and store_id=? and business_date='2099-01-02'
                    """)) {
                close.setObject(1,company);
                close.setObject(2,UUID.fromString(first));
                assertEquals(1,close.executeUpdate());
            }
            var closed = json.readTree(send(view,selection,token).body()).get("cells").get(1);
            assertEquals("conflict",closed.get("status").asString());
            assertEquals("101.02",closed.get("amount").asString());
            try (var revoke = db.prepareStatement("delete from tw.store_grant where tenant_id=? and store_id=?")) {
                revoke.setObject(1,company);
                revoke.setObject(2,UUID.fromString(first));
                assertEquals(1,revoke.executeUpdate());
            }
            assertEquals(404,send(original,batch,token).statusCode());
            assertEquals(404,send(history,null,null).statusCode());
            var current = json.readTree(send(root+"/"+second+"/2099-01-03",null,null).body());
            assertEquals(1,current.get("authorized").size());
            try (var disable = db.prepareStatement("update tw.member set can_publish_targets=false where tenant_id=?")) {
                disable.setObject(1,company);
                assertEquals(1,disable.executeUpdate());
            }
            assertEquals(403,send(view,selection,token).statusCode());
            assertEquals(403,send(original,batch,token).statusCode());
        }
    }

    private void pendingPages(java.sql.Statement seed, String store) throws Exception {
        // Reuse a store UUID in another tenant. The original B delivery must stay invisible.
        var tenant = UUID.randomUUID();
        seed.executeUpdate("""
            insert into tw.tenant values ('%1$s','交付测试');
            insert into tw.region(tenant_id,code,name) values ('%1$s','S','S');
            insert into tw.store(tenant_id,store_id,region_id,code,name)
                select tenant_id,'%2$s',region_id,'P','P' from tw.region where tenant_id='%1$s';
            insert into tw.store(tenant_id,region_id,code,name)
                select tenant_id,region_id,'Q','Q' from tw.region where tenant_id='%1$s';
            insert into tw.member(tenant_id,account_id,role,can_import)
                select '%1$s',account_id,'DATA',true from tw.account where login='upload';
            insert into tw.store_grant select '%1$s',account_id,'%2$s' from tw.account where login='upload';
            insert into tw.delivery(tenant_id,store_id,source,batch,revision,digest,manifest)
                select tenant_id,store_id,'late','part-'||n,r,'test',
                    jsonb_build_object('start','2026-11-30T18:00:00+08:00','end','2026-11-30T20:00:00+08:00',
                        'deadline',case r when 1 then '2026-11-30T20:15:00+08:00' else '2099-11-30T20:15:00+08:00' end,
                        'files','[{"file":"payment-1.csv"}]'::jsonb)
                from tw.store cross join generate_series(1,21) n cross join generate_series(1,2) r
                where tenant_id='%1$s'
            """.formatted(tenant,store));
        assertEquals(200,send("session/companies/"+tenant,"",csrf()).statusCode());
        String path = "companies/"+tenant+"/uploads/pending";
        var json = new JsonMapper();
        var first = json.readTree(send(path,null,null).body());
        assertTrue(first.get("more").asBoolean());
        var names = new java.util.HashSet<String>();
        for (var task : first.get("tasks")) {
            assertEquals(store,task.get("store").asString());
            assertEquals(2,task.get("revision").asInt());
            assertTrue(names.add(task.get("batch").asString()));
        }
        assertEquals(20,names.size());
        assertEquals(first,json.readTree(send(path+"?store="+store+"&source=late&status=open",null,null).body()));
        var second = json.readTree(send(path+"?page=1",null,null).body());
        assertFalse(second.get("more").asBoolean());
        assertEquals(1,second.get("tasks").size());
        assertTrue(names.add(second.get("tasks").get(0).get("batch").asString()));
        assertEquals(1,json.readTree(send(path+"?batch=part-13",null,null).body()).get("tasks").size());
        assertEquals(0,json.readTree(send(path+"?status=overdue",null,null).body()).get("tasks").size());
    }

    @Test
    void uploadWithinCurrentGrant() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "a0000000-0000-0000-0000-000000000001";
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values ('upload',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.executeUpdate();
            seed.executeUpdate("""
                insert into tw.member(tenant_id,account_id,role,can_import)
                select tenant_id,account_id,'DATA',true from tw.tenant cross join tw.account
                where login='upload' and name='甲企业'
                """);
            seed.executeUpdate("""
                insert into tw.store_grant select tenant_id,account_id,store_id
                from tw.store cross join tw.account where code='B' and login='upload'
                """);
            assertEquals(204,send("login","username=upload&password="+password,csrf()).statusCode());
            var context = json.readTree(send("session/companies/"+company,"",csrf()).body());
            assertTrue(context.get("canImport").asBoolean());
            assertFalse(context.get("canConfigureRules").asBoolean());
            assertEquals(403,send("companies/"+company+"/decline-rules",null,null).statusCode());
            assertFalse(context.get("canRecompute").asBoolean());
            assertEquals(403,send("companies/"+company+"/metrics",null,null).statusCode());
            String store = context.get("stores").get(0).get("id").asString();
            String base = "companies/"+company+"/uploads";
            String path = base+"/"+store;
            String list = base+"?store="+store;
            String pending = base+"/pending";
            var response = send(pending,null,null);
            assertEquals(200,response.statusCode());
            var tasks = json.readTree(response.body()).get("tasks");
            assertEquals(1,tasks.size());
            var gap = tasks.get(0);
            assertEquals("B-2026-12-08",gap.get("batch").asString());
            assertEquals(store,gap.get("store").asString());
            assertEquals(2,gap.get("missing").size());
            assertTrue(gap.get("job").isNull());
            assertFalse(response.body().contains("amount"));
            assertEquals(404,send(pending+"?store="+UUID.randomUUID(),null,null).statusCode());
            assertEquals(400,send(pending+"?page=-1",null,null).statusCode());
            assertEquals(400,send(pending+"?source=*",null,null).statusCode());
            assertEquals(400,send(pending+"?status=all",null,null).statusCode());
            assertEquals(0,json.readTree(send(pending+"?day=2026-12-09",null,null).body()).get("tasks").size());
            assertEquals(404,upload(base+"/"+UUID.randomUUID(),"manifest.json").statusCode());
            assertEquals(400,upload(path,"invalid.csv").statusCode());
            var accepted = upload(path,"manifest.json");
            assertEquals(202,accepted.statusCode(),accepted.body());
            var duplicate = json.readTree(upload(path,"manifest.json").body());
            assertTrue(duplicate.get("duplicate").asBoolean());
            assertEquals(json.readTree(accepted.body()).get("id"),duplicate.get("id"));
            String receipt = base+"/"+duplicate.get("id").asString()+"/receipts?store=";
            assertEquals(404,send(receipt+store,null,null).statusCode());
            seed.executeUpdate("""
                update tw.upload set state='waiting',
                    result='{"delivery":"old","missing":["payment-2.csv"]}' where store_id='%s'
                """.formatted(store));
            assertEquals(200,send(receipt+store,null,null).statusCode());
            assertEquals(404,send(receipt+UUID.randomUUID(),null,null).statusCode());
            assertEquals(1,json.readTree(send(list,null,null).body()).get("jobs").size());
            seed.executeUpdate("update tw.member set can_import=false where role='DATA'");
            assertEquals(403,upload(path,"manifest.json").statusCode());
            assertEquals(403,send(list,null,null).statusCode());
            assertEquals(403,send(receipt+store,null,null).statusCode());
            assertEquals(403,send(pending,null,null).statusCode());
            pendingPages(seed,store);
        }
    }

    @Test
    void recomputeWithinCurrentGrant() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "a0000000-0000-0000-0000-000000000001";
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values ('ops',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.executeUpdate();
            seed.executeUpdate("""
                insert into tw.member(tenant_id,account_id,role,can_recompute)
                select tenant_id,account_id,'DATA',true from tw.tenant cross join tw.account
                where login='ops' and name='甲企业'
                """);
            seed.executeUpdate("""
                insert into tw.store_grant select tenant_id,account_id,store_id
                from tw.store cross join tw.account where code='B' and login='ops'
                """);
            assertEquals(204,send("login","username=ops&password="+password,csrf()).statusCode());
            assertEquals(200,send("session/companies/"+company,"",csrf()).statusCode());
            String path = "companies/"+company+"/recomputations";
            var versions = json.readTree(send(path,null,null).body());
            assertEquals(2,versions.size());
            String ticket = path+"/"+versions.get(0).get("version").asString();
            assertEquals(404,send(path+"/"+UUID.randomUUID(),"",csrf()).statusCode());
            var first = send(ticket,"",csrf());
            assertEquals(202,first.statusCode(),first.body());
            assertEquals(first.body(),send(ticket,"",csrf()).body());
            assertEquals("queued",json.readTree(first.body()).get("state").asString());
            seed.executeUpdate("update tw.member set can_recompute=false where role='DATA'");
            assertEquals(403,send(ticket,"",csrf()).statusCode());
            assertEquals(403,send(path,null,null).statusCode());
        }
    }

    @Test
    void delegateAndRevoke() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String first = "a0000000-0000-0000-0000-000000000001";
        String second = "b0000000-0000-0000-0000-000000000002";
        var json = new JsonMapper();
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var seed = db.prepareStatement("""
                with added as (insert into tw.account(login,password_hash)
                    values ('delegate',?) returning account_id)
                insert into tw.member(tenant_id,account_id,role)
                select tenant_id,account_id,'ADMIN' from tw.tenant cross join added
                where name in ('甲企业','乙企业')
                """)) {
            seed.setString(1,encoder.encode(password));
            seed.executeUpdate();
            var ids = new java.util.HashMap<String,String>();
            try (var query = db.createStatement();
                 var rows = query.executeQuery("""
                    select tenant_id,store_id from tw.store where code='A'
                    """)) {
                while (rows.next()) ids.put(rows.getString(1),rows.getString(2));
            }
            String select = "session/companies/";
            String members = "companies/" + first + "/members";
            assertEquals(204, send("login","username=delegate&password="+password,csrf()).statusCode());
            assertEquals(200, send(select+first,"",csrf()).statusCode());
            assertEquals(200,send(members,null,null).statusCode());
            var admin = json.readTree(send("session",null,null).body()).get("accountId").asString();
            assertEquals(0,json.readTree(send(members+"?q="+admin,null,null).body()).size());
            String grant = """
                {"role":"MANAGER","regions":[],"stores":["%s"]}
                """.formatted(ids.get(first));
            String enrollment = """
                {"login":"lead","password":"%s","assignment":%s}
                """.formatted(password,grant);
            assertEquals(403,send(members+"/"+admin+"/access?requestId="+UUID.randomUUID()+"&version=1",grant,csrf()).statusCode());
            String directory = members;
            members += "?requestId="+UUID.randomUUID();
            assertEquals(404,send(members,enrollment.replace(ids.get(first),ids.get(second)),csrf()).statusCode());
            var created = send(members,enrollment,csrf());
            assertEquals(201,created.statusCode());
            var id = json.readTree(created.body()).get("accountId").asString();
            assertEquals(created.body(),send(members,enrollment,csrf()).body());
            assertEquals(409,send(members,enrollment.replace(password,password+"x"),csrf()).statusCode());
            assertEquals(409,send(directory+"?requestId="+UUID.randomUUID(),enrollment,csrf()).statusCode());
            String edit = directory+"/"+id+"/access?version=";
            String firstEdit = edit+"1&requestId="+UUID.randomUUID();
            assertEquals(204,send(firstEdit,grant,csrf()).statusCode());
            assertEquals(204,send(firstEdit,grant,csrf()).statusCode());
            assertEquals(409,send(firstEdit,grant.replace("MANAGER","HQ"),csrf()).statusCode());
            assertEquals(409,send(edit+"1&requestId="+UUID.randomUUID(),grant,csrf()).statusCode());
            assertEquals(400,send(edit+"2&requestId="+UUID.randomUUID(),grant.replace("MANAGER","ADMIN"),csrf()).statusCode());
            assertEquals(400,send(edit+"2&requestId="+UUID.randomUUID(),
                grant.replace("{","{\"canPublishTargets\":true,"),csrf()).statusCode());
            assertEquals(400,send(edit+"2&requestId="+UUID.randomUUID(),
                grant.replace("{","{\"canSelectWindows\":true,"),csrf()).statusCode());
            var directoryRow = json.readTree(send(directory+"?q=lead",null,null).body()).get(0);
            assertEquals(2,directoryRow.get("version").asInt());
            assertEquals(ids.get(first),directoryRow.get("stores").get(0).get("id").asString());
            assertFalse(directoryRow.get("canPublishTargets").asBoolean());
            assertFalse(directoryRow.get("canSelectWindows").asBoolean());
            assertEquals(404,send(edit+"2&requestId="+UUID.randomUUID(),
                grant.replace(ids.get(first),ids.get(second)),csrf()).statusCode());
            assertEquals(200,send(select+second,"",csrf()).statusCode());
            String link = """
                {"existingAccount":"%s","assignment":%s}
                """.formatted(id,grant.replace(ids.get(first),ids.get(second)));
            assertEquals(403,send(directory,null,null).statusCode());
            String secondDirectory = "companies/"+second+"/members";
            assertEquals(0,json.readTree(send(secondDirectory+"?q=lead",null,null).body()).size());
            assertEquals(201,send(secondDirectory+"?requestId="+UUID.randomUUID(),link,csrf()).statusCode());

            var lead = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(204,send(lead,"login","username=lead&password="+password,csrf(lead)).statusCode());
            var visible = json.readTree(send(lead,select+first,"",csrf(lead)).body()).get("stores");
            assertEquals(1,visible.size());
            assertEquals(ids.get(first),visible.get(0).get("id").asString());
            assertEquals(403,send(lead,members,enrollment,csrf(lead)).statusCode());
            assertEquals(403,send(lead,directory,null,null).statusCode());
            assertEquals(200,send(select+first,"",csrf()).statusCode());
            String overview = "companies/"+first+"/overview";
            String exports = "companies/"+first+"/exports/";
            var denied = json.readTree(send(lead,overview,null,null).body());
            assertFalse(denied.get("canExport").asBoolean());
            assertEquals(403,send(lead,exports+denied.get("trace").asString(),"",csrf(lead)).statusCode());
            String permit = grant.replace("{","{\"canExport\":true,");
            assertEquals(204,send(edit+"2&requestId="+UUID.randomUUID(),permit,csrf()).statusCode());
            var report = json.readTree(send(lead,overview,null,null).body());
            assertTrue(report.get("canExport").asBoolean());
            var alert = report.get("rows").get(0).get("alert").get("id").asString();
            String history = "companies/"+first+"/declines/"+alert+"/evidence";
            assertEquals(200,send(lead,history,null,null).statusCode());
            String download = exports+report.get("trace").asString();
            assertEquals(403,send(lead,download,"",null).statusCode());
            assertEquals(404,send(lead,exports+UUID.randomUUID(),"",csrf(lead)).statusCode());
            var file = send(lead,download,"",csrf(lead));
            assertEquals(200,file.statusCode());
            assertTrue(file.body().startsWith("\uFEFF门店编码"));
            assertTrue(file.body().contains(",1400.00,140.00,1260.00,70,20.00,"));
            assertTrue(file.body().contains(",-700.00,"));
            assertFalse(file.body().contains("B 店"));
            assertEquals(3,file.body().lines().count());
            String other = permit.replace(ids.get(first), ids.get(second));
            assertEquals(404,send(edit+"3&requestId="+UUID.randomUUID(),other,csrf()).statusCode());
            assertEquals(file.body(),send(lead,download,"",csrf(lead)).body());
            try (var query = db.createStatement()) {
                var row = query.executeQuery("select store_id from tw.store where code='C'");
                assertTrue(row.next());
                other = permit.replace(ids.get(first),row.getString(1));
                query.executeUpdate("update tw.store set name='南,区\"二\"\n店' where code='C'");
            }
            assertEquals(204,send(edit+"3&requestId="+UUID.randomUUID(),other,csrf()).statusCode());
            assertEquals(404,send(lead,download,"",csrf(lead)).statusCode());
            assertEquals(404,send(lead,history,null,null).statusCode());
            var special = json.readTree(send(lead,overview,null,null).body());
            var quoted = send(lead,exports+special.get("trace").asString(),"",csrf(lead));
            assertEquals(200,quoted.statusCode());
            assertTrue(quoted.body().contains("\"南,区\"\"二\"\"\n店\""));
            assertEquals(204,send(edit+"4&requestId="+UUID.randomUUID(),permit,csrf()).statusCode());
            for (int i=0;i<5;i++) {
                report = json.readTree(send(lead,overview,null,null).body());
            }
            assertEquals(404,send(lead,download,"",csrf(lead)).statusCode());
            download = exports+report.get("trace").asString();
            assertEquals(204,send(edit+"5&requestId="+UUID.randomUUID(),grant,csrf()).statusCode());
            assertEquals(403,send(lead,download,"",csrf(lead)).statusCode());
            String targets = grant.replace("MANAGER","HQ").replace("{","{\"canPublishTargets\":true,");
            String windows = grant.replace("MANAGER","DATA").replace("{","{\"canSelectWindows\":true,");
            String scope = "companies/"+first+"/scope";
            assertEquals(204,send(edit+"6&requestId="+UUID.randomUUID(),targets,csrf()).statusCode());
            assertTrue(json.readTree(send(lead,scope,null,null).body()).get("canPublishTargets").asBoolean());
            String token = csrf();
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var gate = new java.util.concurrent.CyclicBarrier(2);
                java.util.concurrent.Callable<Integer> replace = () -> {
                    gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return send(edit+"7&requestId="+UUID.randomUUID(),windows,token).statusCode();
                };
                var left = pool.submit(replace);
                var right = pool.submit(replace);
                assertEquals(java.util.List.of(204,409),java.util.stream.Stream.of(left.get(),right.get()).sorted().toList());
            }
            var data = json.readTree(send(lead,scope,null,null).body());
            assertFalse(data.get("canPublishTargets").asBoolean());
            assertTrue(data.get("canSelectWindows").asBoolean());
            String revoke = directory+"/"+id+"/revoke?version=8&requestId="+UUID.randomUUID();
            assertEquals(204,send(revoke,"",csrf()).statusCode());
            assertEquals(204,send(revoke,"",csrf()).statusCode());
            assertEquals(409,send(edit+"8&requestId="+UUID.randomUUID(),windows,csrf()).statusCode());
            assertEquals(403,send(lead,"companies/"+first+"/scope",null,null).statusCode());
            assertEquals(200,send(lead,select+second,"",csrf(lead)).statusCode());
        }
    }

    // Two independent selectors plus a reader would exceed the shared per-minute login quota.
    @Nested
    @DirtiesContext(classMode=DirtiesContext.ClassMode.BEFORE_CLASS)
    class DailyAndPeriodReports {
        private void verifyRanks(String select,String day,String p2) throws Exception {
            var json = new JsonMapper();
            var reader = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(204,send(reader,"login","username=region_reader&password="+password,csrf(reader)).statusCode());
            assertEquals(200,send(reader,select,"",csrf(reader)).statusCode());
            var ranks = json.readTree(send(reader,day+"08",null,null).body()).get("regions");
            assertNotNull(ranks);
            assertEquals(3,ranks.size());
            // 499.99 / 500 and 500 / 500 both display 100.00%, but only the latter ties PAIR.
            for (int i=0;i<3;i++) {
                assertEquals(java.util.List.of("PAIR","TIE","NEAR").get(i),ranks.get(i).get("region").get("code").asString());
                assertEquals(i==2?3:1,ranks.get(i).get("rank").asInt());
                assertEquals("100.00",ranks.get(i).get("summary").get("progress").get("rate").asString());
            }
            var combined = ranks.get(0).get("summary").get("progress");
            assertEquals("1500.00",combined.get("actual").asString());
            assertEquals("1500.00",combined.get("target").asString());
            assertEquals("0.00",combined.get("difference").asString());
            var unassigned = json.readTree(send(reader,day+"11",null,null).body()).get("regions");
            var unknown = unassigned.get(unassigned.size()-1);
            assertTrue(unknown.get("region").isNull());
            assertTrue(unknown.get("rank").isNull());
            assertEquals(1,unknown.get("summary").get("progress").get("unresolved").asInt());
            for (var suffix : java.util.List.of("09","10","08&store="+p2)) {
                var rows = json.readTree(send(reader,day+suffix,null,null).body()).get("regions");
                assertFalse(rows.isEmpty());
                for (var row : rows) assertTrue(row.get("rank").isNull());
            }
        }

        @Test
        void periodReports() throws Exception {
            assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
            String company = "d0000000-0000-0000-0000-000000000030";
            String path = "companies/"+company+"/periods";
            String select = "session/companies/"+company;
            var json = new JsonMapper();
            try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"),"tw_migrate","");
                 var seed = db.prepareStatement("""
                     update tw.account set password_hash=? where login in ('period_reader','period_manager','region_reader')
                     """)) {
                seed.setString(1,encoder.encode(password));
                assertEquals(3,seed.executeUpdate());
                String login = "username=period_reader&password="+password;
                assertEquals(204,send("login",login,csrf()).statusCode());
                var scope = json.readTree(send(select,"",csrf()).body());
                var ids = new java.util.HashMap<String,String>();
                for (var shop : scope.get("stores")) ids.put(shop.get("code").asString(),shop.get("id").asString());
                var p1 = ids.get("P1");
                var p2 = ids.get("P2");
                var p3 = ids.get("P3");
                var query = path+"?period=WEEK&day=2026-12-01&store="+p1;
                var month = query.replace("WEEK","MONTH");
                var calendar = crossMonth(path,select,login,query,p1,p2);
                var day = path+"?period=DAY&day=2026-12-";
                verifyRanks(select,day,p2);
                var pair = json.readTree(send(day+"08",null,null).body());
                var csv = path+"/"+pair.get("trace").asString()+"/export";
                var firstCsv = send(csv,"",csrf());
                assertEquals(200,firstCsv.statusCode());
                assertTrue(firstCsv.headers().firstValue("Content-Type").orElseThrow().startsWith("text/csv"));
                assertTrue(firstCsv.body().contains(pair.get("trace").asString()));
                assertTrue(firstCsv.body().contains("1500.00,1500.00,,0.00,100.00"));
                assertTrue(firstCsv.body().contains("Asia/Shanghai,3,区域,\"PAIR\",\"双店区\",1,"));
                var result = pair.get("total").get("progress");
                assertEquals("100.00",result.get("rate").asString());
                assertEquals("1500.00",result.get("target").asString());
                assertEquals("1500.00",result.get("actual").asString());
                assertEquals("0.00",result.get("difference").asString());
                var missingTarget = json.readTree(send(day+"09",null,null).body()).get("total").get("progress");
                assertEquals("1500.00",missingTarget.get("actual").asString());
                assertTrue(missingTarget.get("target").isNull());
                assertEquals("1000.00",missingTarget.get("knownTarget").asString());
                assertTrue(missingTarget.get("rate").isNull());
                assertEquals(1,missingTarget.get("gaps").get("NO_TARGET").asInt());
                var missing = json.readTree(send(day+"10",null,null).body()).get("total").get("progress");
                assertTrue(missing.get("actual").isNull());
                assertEquals("1500.00",missing.get("target").asString());
                assertTrue(missing.get("difference").isNull());
                assertEquals(1,missing.get("gaps").get("PARTIAL").asInt());
                assertEquals(404,send(calendar,null,null).statusCode());
                var expired = calendar.substring(0,calendar.indexOf("/stores/"))+"/export";
                assertEquals(404,send(expired,"",csrf()).statusCode());
                var original = path+"/"+pair.get("trace").asString()+"/stores/"+p2;
                try (var close = db.prepareStatement("""
                        insert into tw.store_calendar
                        select tenant_id,store_id,business_date,revision+1,region_id,'{}'::tstzrange[]
                        from tw.store_calendar where tenant_id=? and store_id=? and business_date='2026-12-08'
                        """)) {
                    close.setObject(1,UUID.fromString(company));
                    close.setObject(2,UUID.fromString(p3));
                    assertEquals(1,close.executeUpdate());
                }
                assertEquals("COMPLETE",json.readTree(send(original.replace(p2,p3),null,null).body())
                    .get("days").get(0).get("status").asString());
                assertEquals(firstCsv.body(),send(csv,"",csrf()).body());
                var revisedReport = json.readTree(send(day+"08",null,null).body());
                var revised = revisedReport.get("total").get("progress");
                var currentCsv = path+"/"+revisedReport.get("trace").asString()+"/export";
                var conflict = send(currentCsv,"",csrf());
                assertEquals(200,conflict.statusCode());
                assertTrue(conflict.body().contains("TARGET_CONFLICT"));
                assertFalse(conflict.body().contains("1500.00,1500.00,,0.00,100.00"));
                assertTrue(revised.get("rate").isNull());
                assertEquals("1500.00",revised.get("knownTarget").asString());
                assertEquals(1,revised.get("gaps").get("TARGET_CONFLICT").asInt());
                try (var revoke = db.prepareStatement("""
                        delete from tw.store_grant where tenant_id=? and store_id=?
                        and account_id=(select account_id from tw.account where login='period_reader')
                        """)) {
                    revoke.setObject(1,UUID.fromString(company));
                    revoke.setObject(2,UUID.fromString(p3));
                    assertEquals(1,revoke.executeUpdate());
                }
                for (var export : java.util.List.of(csv,currentCsv)) {
                    var denied = send(export,"",csrf());
                    assertEquals(404,denied.statusCode());
                    assertFalse(denied.body().contains("P3"));
                    assertFalse(denied.body().contains("1500.00"));
                }
                try (var audit = db.prepareStatement("""
                        select count(*) from tw.audit where action='PERIOD_EXPORTED' and target=?
                        """)) {
                    audit.setObject(1,UUID.fromString(pair.get("trace").asString()));
                    var records = audit.executeQuery();
                    assertTrue(records.next());
                    assertEquals(2,records.getInt(1));
                }
                assertEquals(404,send(original,null,null).statusCode());
                assertEquals(404,send(original+"/days/2026-12-08",null,null).statusCode());
                assertEquals(404,send(day+"08&store="+p3,null,null).statusCode());
                var reduced = send(day+"08",null,null);
                assertFalse(reduced.body().contains(p3));
                assertFalse(reduced.body().contains("周期店P3"));
                assertEquals("90.00",json.readTree(reduced.body()).get("total").get("progress").get("rate").asString());
                var subset = json.readTree(reduced.body()).get("regions");
                var limited = subset.get(subset.size()-1);
                assertEquals("PAIR",limited.get("region").get("code").asString());
                assertTrue(limited.get("limited").asBoolean());
                assertTrue(limited.get("rank").isNull());
                var subsetCsv = send(path+"/"+json.readTree(reduced.body()).get("trace").asString()+"/export","",csrf());
                assertEquals(200,subsetCsv.statusCode());
                assertTrue(subsetCsv.body().contains("区域（仅授权范围）"));
                assertFalse(subsetCsv.body().contains("P3"));
                assertEquals(1,limited.get("stores").size());
                var future = json.readTree(send(path+"?period=DAY&day=2099-12-08&store="+p2,null,null).body());
                assertTrue(future.get("cutoff").isNull());
                assertTrue(future.get("regions").get(0).get("rank").isNull());
                assertTrue(future.get("total").get("progress").isNull());
                assertEquals("250.00",future.get("total").get("plan").get("target").asString());
                var manager = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
                assertEquals(204,send(manager,"login","username=period_manager&password="+password,csrf(manager)).statusCode());
                assertEquals(200,send(manager,select,"",csrf(manager)).statusCode());
                var own = json.readTree(send(manager,day+"08",null,null).body());
                assertFalse(own.get("canExport").asBoolean());
                assertEquals(403,send(manager,path+"/"+own.get("trace").asString()+"/export","",csrf(manager)).statusCode());
                assertTrue(own.get("regions").isEmpty());
                assertEquals(1,own.get("stores").size());
                assertEquals(p2,own.get("stores").get(0).get("store").get("id").asString());
                assertEquals(404,send(manager,query,null,null).statusCode());
                assertEquals(400,send(path+"?period=YEAR",null,null).statusCode());
                assertEquals(400,send(path+"?period=WEEK&day=9999-12-31",null,null).statusCode());
                try (var many = db.prepareStatement("""
                        with extra as (
                            insert into tw.store(tenant_id,region_id,code,name)
                            select tenant_id,region_id,'BULK'||n,'范围'||n
                            from tw.region cross join generate_series(1,500) n where tenant_id=? and code='CROSS'
                            returning tenant_id,store_id
                        )
                        insert into tw.store_grant
                        select tenant_id,account_id,store_id from extra cross join tw.account where login='period_reader'
                        """)) {
                    many.setObject(1,UUID.fromString(company));
                    assertEquals(500,many.executeUpdate());
                }
                assertEquals(413,send(path+"?period=MONTH&day=2026-12-01",null,null).statusCode());
                assertEquals(200,send(month,null,null).statusCode());
                var large = json.readTree(send(day+"08",null,null).body());
                assertTrue(large.get("stores").size()>500);
                var largeCsv = path+"/"+large.get("trace").asString()+"/export";
                assertEquals(413,send(largeCsv,"",csrf()).statusCode());
            }
        }

        private String crossMonth(String path, String select, String login, String query, String p1, String p2) throws Exception {
            var json = new JsonMapper();
            var response = send(query,null,null);
            assertEquals(200,response.statusCode());
            var week = json.readTree(response.body());
            assertEquals("2026-11-30",week.get("start").asString());
            assertEquals("2026-12-06",week.get("end").asString());
            assertEquals("2026-12-06",week.get("cutoff").asString());
            assertFalse(response.body().contains("windows"));
            var progress = week.get("total").get("progress");
            assertEquals(2,progress.get("expected").asInt());
            assertEquals(2,progress.get("complete").asInt());
            assertEquals(2,progress.get("targeted").asInt());
            assertEquals("1500.00",progress.get("actual").asString());
            assertEquals("1600.00",progress.get("target").asString());
            assertEquals("-100.00",progress.get("difference").asString());
            assertEquals("93.75",progress.get("rate").asString());
            var calendar = path+"/"+week.get("trace").asString()+"/stores/"+p1;
            var first = json.readTree(send(calendar,null,null).body()).get("days").get(0);
            assertEquals("2026-11-30",first.get("day").asString());
            assertEquals("CROSS",first.get("region").get("code").asString());
            assertEquals(2,first.get("targetRevision").asInt());
            assertEquals("800.00",first.get("target").asString());
            assertEquals("900.00",first.get("net").asString());
            assertEquals(400,send(calendar+"?page=-1",null,null).statusCode());
            assertEquals(404,send(calendar.replace(p1,p2),null,null).statusCode());
            assertEquals(404,send(calendar+"/days/2026-11-29",null,null).statusCode());
            var monday = calendar+"/days/2026-11-30";
            var details = send(monday,null,null);
            assertEquals("cashier",json.readTree(details.body()).get("source").asString());
            assertTrue(json.readTree(details.body()).get("windows").get(0).get("selected").asBoolean());
            var other = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            assertEquals(204,send(other,"login",login,csrf(other)).statusCode());
            assertEquals(200,send(other,select,"",csrf(other)).statusCode());
            assertEquals(404,send(other,calendar,null,null).statusCode());
            var csv = path+"/"+week.get("trace").asString()+"/export";
            assertEquals(404,send(other,csv,"",csrf(other)).statusCode());
            var month = query.replace("WEEK","MONTH");
            var november = json.readTree(send(month.replace("12-01","11-30"),null,null).body());
            assertEquals("900.00",november.get("total").get("progress").get("actual").asString());
            var december = json.readTree(send(month,null,null).body());
            assertEquals("600.00",december.get("total").get("progress").get("actual").asString());
            var second = json.readTree(send(path+"/"+december.get("trace").asString()+"/stores/"+p1+"?page=1",null,null).body());
            assertEquals(11,second.get("days").size());
            assertEquals("2026-12-21",second.get("days").get(0).get("day").asString());
            assertEquals("CLOSED",second.get("days").get(0).get("status").asString());
            return calendar;
        }

        private String choice(String review, int... selected) {
            var detail = new JsonMapper().readTree(review);
            var ids = new java.util.ArrayList<String>();
            for (var window : detail.get("windows")) ids.add(window.get("version").asString());
            var keep = java.util.Arrays.stream(selected).mapToObj(ids::get).toList();
            return """
                {"day":"2026-12-08","source":"cashier","sourceVersion":1,"calendarRevision":1,
                 "selectionVersion":%s,"candidates":%s,"selected":%s}
                """.formatted(detail.get("selectionVersion"),new JsonMapper().writeValueAsString(ids),
                              new JsonMapper().writeValueAsString(keep)).strip();
        }

        @Test
        void concurrentChoice() throws Exception {
            assertEquals("isolated",System.getenv("TW_TEST_CLUSTER"));
            String company = "d0000000-0000-0000-0000-000000000030";
            try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
                 var seed = db.prepareStatement("""
                     update tw.account set password_hash=? where login in ('daily_results','daily_selector','daily_peer')
                     """);
                 var peer = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
                 var hq = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
                seed.setString(1,encoder.encode(password));
                assertEquals(3,seed.executeUpdate());
                var json = new JsonMapper();
                var ids = new java.util.HashMap<String,String>();
                for (var entry : java.util.Map.of(client,"daily_selector",peer,"daily_peer",hq,"daily_results").entrySet()) {
                    var user = entry.getKey();
                    assertEquals(204,send(user,"login","username="+entry.getValue()+"&password="+password,csrf(user)).statusCode());
                    var scope = json.readTree(send(user,"session/companies/"+company,"",csrf(user)).body());
                    for (var shop : scope.get("stores")) ids.put(shop.get("code").asString(),shop.get("id").asString());
                }
                String daily = "companies/"+company+"/overview/daily?day=2026-12-08&store=";
                String path = "companies/"+company+"/stores/"+ids.get("D17")+"/window-selections";
                String query = "?day=2026-12-08";
                assertEquals(403,send(hq,path+query,null,null).statusCode());
                assertEquals(403,send(daily+ids.get("D17"),null,null).statusCode());
                assertEquals(404,send(path.replace(ids.get("D17"),ids.get("D2"))+query,null,null).statusCode());
                String review = send(path+query,null,null).body();
                var data = json.readTree(review);
                assertFalse(data.has("net") || data.has("paid") || data.has("refund"));
                assertEquals("OVERLAP",data.get("status").asString());
                assertEquals(1,data.get("collisions").size());
                assertEquals(3,data.get("windows").size());
                String valid = choice(review,0,1);
                String preview = path+"/preview";
                var gaps = json.readTree(send(preview,choice(review,0),csrf()).body());
                assertEquals(1,gaps.get("gaps").size());
                assertFalse(gaps.get("complete").asBoolean());
                var conflicts = json.readTree(send(preview,choice(review,0,1,2),csrf()).body());
                assertEquals(1,conflicts.get("conflicts").size());
                assertFalse(conflicts.get("complete").asBoolean());
                String payload = "{\"requestId\":\""+UUID.randomUUID()+"\",\"input\":"+valid+",\"reason\":\"保留完整晚段\"}";
                var incomplete = send(path,payload.replace(valid,choice(review,0)),csrf());
                assertEquals(400,incomplete.statusCode());
                assertEquals("GAP",json.readTree(incomplete.body()).get("issue").asString());
                assertEquals(400,send(path,payload.replace(valid,choice(review,0,1,2)),csrf()).statusCode());
                assertEquals(400,send(path,payload.replace("保留完整晚段"," "),csrf()).statusCode());
                assertEquals(403,send(hq,path,payload,csrf(hq)).statusCode());
                String outside = path.replace(ids.get("D17"),ids.get("D11"));
                String span = send(outside+query,null,null).body();
                assertEquals(400,send(outside+"/preview",choice(span,1),csrf()).statusCode());
                assertTrue(json.readTree(send(outside+"/preview",choice(span,0,2),csrf()).body()).get("complete").asBoolean());
                String mismatch = path.replace(ids.get("D17"),ids.get("D12"));
                String wrong = send(mismatch+query,null,null).body();
                assertEquals(409,send(mismatch,payload.replace(valid,choice(wrong,0,2)),csrf()).statusCode());
                assertTrue(json.readTree(send(preview,valid,csrf()).body()).get("complete").asBoolean());
                String leftToken = csrf();
                String rightToken = csrf(peer);
                HttpClient winner;
                try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                    var gate = new java.util.concurrent.CyclicBarrier(2);
                    var left = pool.submit(() -> {
                        gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                        return send(path,payload,leftToken).statusCode();
                    });
                    var right = pool.submit(() -> {
                        gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                        return send(peer,path,payload,rightToken).statusCode();
                    });
                    assertEquals(java.util.List.of(201,409),java.util.stream.Stream.of(left.get(),right.get()).sorted().toList());
                    winner = left.get()==201 ? client : peer;
                }
                assertEquals(201,send(winner,path,payload,csrf(winner)).statusCode());
                assertEquals(409,send(winner,path,payload.replace("完整晚段","午段"),csrf(winner)).statusCode());
                var after = json.readTree(send(hq,daily+ids.get("D17"),null,null).body());
                assertEquals("1650.00",after.get("net").asString());
                assertEquals(1,after.get("selectionVersion").asInt());
                assertEquals(3,after.get("windows").size());
                assertFalse(after.get("windows").get(2).get("selected").asBoolean());
                var retained = json.readTree(send(hq,daily+ids.get("D13"),null,null).body());
                assertEquals("1650.00",retained.get("net").asString());
                assertEquals(1,retained.get("selectionVersion").asInt());
                for (var code : java.util.List.of("D14","D15","D16")) {
                    var changed = json.readTree(send(hq,daily+ids.get(code),null,null).body());
                    assertEquals(code.equals("D16")?"STALE":"REVIEW",changed.get("status").asString(),code);
                    assertTrue(changed.get("net").isNull());
                }
                String corrected = path.replace(ids.get("D17"),ids.get("D14"));
                String updated = choice(send(corrected+query,null,null).body(),0,1);
                String confirm = payload.replace(valid,updated);
                HttpClient other = winner==client ? peer : client;
                assertEquals(409,send(other,corrected,confirm.replace("selectionVersion\":1","selectionVersion\":null"),csrf(other)).statusCode());
                assertEquals(201,send(other,corrected,confirm,csrf(other)).statusCode());
                var revised = json.readTree(send(hq,daily+ids.get("D14"),null,null).body());
                assertEquals("1640.00",revised.get("net").asString());
                assertEquals(2,revised.get("selectionVersion").asInt());
                try (var revoke = db.prepareStatement("""
                    update tw.member set can_select_windows=false where tenant_id=? and role='DATA'
                    """)) {
                    revoke.setObject(1,UUID.fromString(company));
                    assertEquals(2,revoke.executeUpdate());
                }
                assertEquals(403,send(winner,path,payload,csrf(winner)).statusCode());
            }
        }
    }

    @Test
    void dailyCoverage() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "d0000000-0000-0000-0000-000000000030";
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var seed = db.prepareStatement("update tw.account set password_hash=? where login='daily_reader'")) {
            seed.setString(1,encoder.encode(password));
            assertEquals(1,seed.executeUpdate());
            assertEquals(204,send("login","username=daily_reader&password="+password,csrf()).statusCode());
            var json = new JsonMapper();
            var scope = json.readTree(send("session/companies/"+company,"",csrf()).body());
            var ids = new java.util.HashMap<String,String>();
            for (var shop : scope.get("stores")) ids.put(shop.get("code").asString(),shop.get("id").asString());
            String daily = "companies/"+company+"/overview/daily?day=2026-12-08&store=";
            assertEquals(403,send("companies/"+company+"/stores/"+ids.get("D3")
                +"/window-selections?day=2026-12-08",null,null).statusCode());
            var full = json.readTree(send(daily+ids.get("D1"),null,null).body());
            assertEquals("COMPLETE",full.get("status").asString());
            assertEquals("1650.00",full.get("net").asString());
            assertEquals("1800.00",full.get("paid").asString());
            assertEquals("150.00",full.get("refund").asString());
            assertEquals("cashier",full.get("source").asString());
            assertEquals(1,full.get("sourceVersion").asInt());
            assertEquals(2,full.get("windows").size());
            assertEquals(2,full.get("covered").size());
            assertEquals(0,full.get("gaps").size());
            var incomplete = java.util.Map.of("D2","PARTIAL","D3","OVERLAP","D4","OUTSIDE","D5","CLOSED",
                "D6","CLOSED_CONFLICT","D7","NO_SOURCE","D8","UNRECONCILED",
                "D11","OVERLAP","D12","UNRECONCILED");
            for (var entry : incomplete.entrySet()) {
                var row = json.readTree(send(daily+ids.get(entry.getKey()),null,null).body());
                assertEquals(entry.getValue(),row.get("status").asString(),entry.getKey());
                assertTrue(row.get("net").isNull());
                assertTrue(row.get("paid").isNull());
                assertTrue(row.get("refund").isNull());
            }
            String amounts = "companies/"+company+"/periods?period=DAY&day=2026-12-08&store=";
            var negative = json.readTree(send(amounts+ids.get("D9"),null,null).body()).get("total").get("progress");
            assertEquals("-5.00",negative.get("actual").asString());
            assertTrue(negative.get("rate").isNull());
            assertEquals("0.00",json.readTree(send(amounts+ids.get("D10"),null,null).body())
                .get("total").get("progress").get("actual").asString());
            var retained = json.readTree(send(amounts+ids.get("D13"),null,null).body());
            assertEquals("1650.00",retained.get("total").get("progress").get("actual").asString());
            var evidence = "companies/"+company+"/periods/"+retained.get("trace").asString()+"/stores/"
                +ids.get("D13")+"/days/2026-12-08";
            assertEquals(1,json.readTree(send(evidence,null,null).body()).get("selectionVersion").asInt());
            for (var shop : java.util.List.of("D15","D16")) {
                var withheld = json.readTree(send(amounts+ids.get(shop),null,null).body()).get("total").get("progress");
                assertTrue(withheld.get("actual").isNull());
                assertEquals(1,withheld.get("gaps").get(shop.equals("D15")?"REVIEW":"STALE").asInt());
            }
            assertEquals("DAILY",json.readTree(send(daily+ids.get("D2"),null,null).body())
                .get("region").get("code").asString());
            assertEquals("BEFORE_START",json.readTree(send(daily.replace("2026","2025")+ids.get("D1"),null,null)
                .body()).get("status").asString());
            assertEquals("ONGOING",json.readTree(send(daily.replace("2026","2099")+ids.get("D1"),null,null)
                .body()).get("status").asString());
            assertEquals("-5.00",json.readTree(send(daily+ids.get("D9"),null,null).body()).get("net").asString());
            assertEquals("0.00",json.readTree(send(daily+ids.get("D10"),null,null).body()).get("net").asString());
            assertEquals("NO_CALENDAR",json.readTree(send(daily.replace("-08","-07")+ids.get("D1"),null,null)
                .body()).get("status").asString());
            try (var change = db.prepareStatement("""
                insert into tw.store_calendar
                select tenant_id,store_id,business_date,2,region_id,shift_hours
                from tw.store_calendar where store_id=? and business_date='2026-12-08'
                """)) {
                change.setObject(1,UUID.fromString(ids.get("D1")));
                assertEquals(1,change.executeUpdate());
            }
            assertEquals("STALE",json.readTree(send(daily+ids.get("D1"),null,null).body()).get("status").asString());
        }
    }

    @Test
    void organization() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String company = "a0000000-0000-0000-0000-000000000001";
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var seed = db.prepareStatement("""
                 with added as (
                     insert into tw.account(login,password_hash) values ('orgadmin',?) returning account_id
                 )
                 insert into tw.member(tenant_id,account_id,role)
                 select 'a0000000-0000-0000-0000-000000000001',account_id,'ADMIN' from added
                 """)) {
            seed.setString(1,encoder.encode(password));
            seed.executeUpdate();
            assertEquals(204, send("login","username=orgadmin&password=" + password,csrf()).statusCode());
            assertEquals(200, send("session/companies/" + company,"",csrf()).statusCode());
            String path = "companies/" + company + "/organization/regions";
            assertEquals(200,send(path,null,null).statusCode());
            String regionRequest = UUID.randomUUID().toString();
            String data = """
                {"requestId":"%s","name":"North","code":"N"}
                """.formatted(regionRequest);
            assertEquals(400, send(path, data.replace("North"," "), csrf()).statusCode());
            var region = send(path, data, csrf());
            assertEquals(201, region.statusCode());
            var json = new JsonMapper();
            var regionId = json.readTree(region.body()).get("regionId").asString();
            assertEquals(region.body(),send(path,data,csrf()).body());
            assertEquals(409,send(path,data.replace("North","South"),csrf()).statusCode());
            data = data.replace(regionRequest,UUID.randomUUID().toString());
            assertEquals(409,send(path,data,csrf()).statusCode());
            assertEquals(400,send(path+"?page=-1",null,null).statusCode());
            assertEquals(regionId,json.readTree(send(path+"?q=north",null,null).body()).get(0).get("id").asString());
            String stores = path + "/" + regionId + "/stores";
            assertEquals(404, send(path + "/" + UUID.randomUUID() + "/stores", data, csrf()).statusCode());
            var created = send(stores,data,csrf());
            assertEquals(201,created.statusCode());
            assertEquals(created.body(),send(stores,data,csrf()).body());
            String directory = "companies/"+company+"/organization/stores";
            String store = directory+"/"+json.readTree(created.body()).get("storeId").asString();
            String ready = "companies/"+company+"/organization/readiness?day=2026-12-08";
            var report = send(ready,null,null);
            assertEquals(200,report.statusCode());
            var storesByCode = json.readTree(report.body());
            var a = storesByCode.get(0);
            assertEquals("A",a.get("code").asString());
            assertEquals(3,a.get("windows").asInt());
            assertTrue(a.get("comparable").asInt()>0);
            assertTrue(a.get("mapped").asBoolean());
            assertTrue(a.get("inventory").asBoolean());
            assertEquals(0,storesByCode.get(1).get("posted").asInt());
            assertEquals(0,storesByCode.get(2).get("comparable").asInt());
            assertFalse(report.body().matches("(?s).*(fen|amount|orders|login|event|password|notes|requestId|net|refund|demo).*"));
            assertEquals("[]",send(ready+"&q=north&page=1",null,null).body());
            assertEquals(400,send(ready+"&page=-1",null,null).statusCode());
            assertEquals(400,send(ready.replace("2026","0000"),null,null).statusCode());
            String north = ready+"&q=north";
            var before = json.readTree(send(north,null,null).body()).get(0);
            assertEquals(0,before.get("windows").asInt());
            assertTrue(before.get("calendarRevision").isNull());
            assertFalse(before.get("viewer").asBoolean());
            assertEquals(403,send("companies/"+company+"/overview/daily?day=2026-12-08&store="
                +json.readTree(created.body()).get("storeId").asString(),null,null).statusCode());
            String sources = store+"/primary-sources";
            var emptySources = send(sources,null,null);
            assertEquals(200,emptySources.statusCode());
            assertEquals("[]",emptySources.body());
            String calendar = store+"/calendar/2026-12-08";
            String calendarChange = calendar+"?requestId="+UUID.randomUUID();
            String start = store+"/statistics-start";
            String stale = "companies/"+company+"/organization/stale-windows?store="
                + json.readTree(created.body()).get("storeId").asString();
            try (var metric = db.prepareStatement("""
                insert into tw.metric_version(tenant_id,store_id,source,starts_at,ends_at,definition,generation,result)
                select tenant_id,store_id,'test-lunch','2026-12-08 10:00:05+08','2026-12-08 12:00+08',3,generation,
                       '{"net_fen":123456}'::jsonb from tw.input_clock where store_id=?
                """)) {
                metric.setObject(1,UUID.fromString(json.readTree(created.body()).get("storeId").asString()));
                assertEquals(1,metric.executeUpdate());
            }
            assertEquals("[]",send(stale,null,null).body());
            String firstSource = """
                {"requestId":"%s","version":0,"effectiveDate":"2000-01-01","source":"test-lunch","inventory":"CHANGES"}
                """.formatted(UUID.randomUUID());
            assertEquals(400,send(sources,firstSource.replace("CHANGES","INVALID"),csrf()).statusCode());
            assertEquals(400,send(sources,firstSource.replace("test-lunch","test lunch"),csrf()).statusCode());
            var firstReceipt = send(sources,firstSource,csrf());
            assertEquals(201,firstReceipt.statusCode());
            assertEquals(firstReceipt.body(),send(sources,firstSource,csrf()).body());
            assertEquals(409,send(sources,firstSource.replace("test-lunch","wrong"),csrf()).statusCode());
            assertTrue(send(stale,null,null).body().contains("test-lunch"));
            assertEquals(409,send(sources,firstSource.replace("2000-01-01","2001-01-01").replace(":0",":1")
                .replace(json.readTree(firstSource).get("requestId").asString(),UUID.randomUUID().toString()),csrf()).statusCode());
            String sourceToken = csrf();
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var changes = new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
                var gate = new java.util.concurrent.CyclicBarrier(2);
                for (int i=1;i<=2;i++) {
                    String change = """
                        {"requestId":"%s","version":1,"effectiveDate":"9998-01-0%d","source":"next","inventory":"SNAPSHOT"}
                        """.formatted(UUID.randomUUID(),i);
                    changes.add(pool.submit(() -> {
                        gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                        return send(sources,change,sourceToken);
                    }));
                }
                var codes = new java.util.TreeSet<Integer>();
                for (var change : changes) codes.add(change.get().statusCode());
                assertEquals(java.util.Set.of(201,409),codes);
            }
            var history = json.readTree(send(sources,null,null).body());
            assertEquals(2,history.size());
            assertEquals(2,history.get(0).get("version").asInt());
            assertEquals("test-lunch",history.get(1).get("source").asString());
            assertEquals("[]",send(sources+"?page=1",null,null).body());
            assertEquals(400,send(sources+"?page=-1",null,null).statusCode());
            var chosen = json.readTree(send(north,null,null).body()).get(0);
            assertEquals("test-lunch",chosen.get("source").asString());
            assertEquals("CHANGES",chosen.get("evidence").asString());
            assertEquals(1,chosen.get("sourceVersion").asInt());
            assertEquals("next",json.readTree(send(north.replace("2026","9999"),null,null).body())
                .get(0).get("source").asString());
            var requestId = UUID.randomUUID().toString();
            String date = """
                {"requestId":"%s","date":"2026-11-20"}
                """.formatted(requestId);
            var listing = send(directory+"?q=north",null,null);
            assertEquals(1,json.readTree(listing.body()).size());
            assertTrue(json.readTree(listing.body()).get(0).get("statisticsStart").isNull());
            assertEquals(404,send(directory+"/"+UUID.randomUUID()+"/statistics-start",date,csrf()).statusCode());
            String token = csrf();
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var submissions = new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
                var gate = new java.util.concurrent.CyclicBarrier(2);
                for (int i=0;i<2;i++) submissions.add(pool.submit(() -> {
                    gate.await(5,java.util.concurrent.TimeUnit.SECONDS);
                    return send(start,date,token);
                }));
                for (var response : submissions) assertEquals(201,response.get().statusCode());
            }
            assertEquals(409,send(start,date.replace("2026-11-20","2026-11-21"),csrf()).statusCode());
            assertEquals(409,send(start,date.replace(requestId,UUID.randomUUID().toString()),csrf()).statusCode());
            assertTrue(send(directory+"?q=north",null,null).body().contains("2026-11-20"));
            try (var check = db.prepareStatement("select count(*) from tw.audit where request_id=?")) {
                check.setObject(1,UUID.fromString(requestId));
                var audit = check.executeQuery();
                assertTrue(audit.next());
                assertEquals(1,audit.getInt(1));
            }
            assertEquals(0,json.readTree(send(calendar,null,null).body()).get("revision").asInt());
            String shift = """
                {"revision":0,"shifts":[
                  {"opens":"2026-12-08T10:00:00+08:00","closes":"2026-12-08T15:00:00+08:00"},
                  {"opens":"2026-12-08T15:00:00+08:00","closes":"2026-12-09T01:00:00+08:00"}]}
                """;
            assertEquals(400,send(calendarChange,shift.replace("10:00","16:00"),csrf()).statusCode());
            assertEquals(201,send(calendarChange,shift,csrf()).statusCode());
            assertEquals(201,send(calendarChange,shift,csrf()).statusCode());
            assertEquals(409,send(calendarChange,shift.replace("01:00","01:01"),csrf()).statusCode());
            assertEquals(409,send(calendar+"?requestId="+UUID.randomUUID(),shift,csrf()).statusCode());
            var actual = json.readTree(send(calendar,null,null).body());
            assertEquals(2,actual.get("shifts").size());
            assertEquals(1,actual.get("revision").asInt());
            assertEquals(201,send(calendar+"?requestId="+UUID.randomUUID(),"{\"revision\":1,\"shifts\":[]}",csrf()).statusCode());
            assertEquals(2,json.readTree(send(calendar,null,null).body()).get("revision").asInt());
            assertEquals(1,json.readTree(send(calendarChange,shift,csrf()).body()).get("revision").asInt());
            var pending = send(stale,null,null);
            assertEquals(200,pending.statusCode());
            assertTrue(pending.body().contains("test-lunch"));
            assertFalse(pending.body().contains("123456"));
            var after = send(north,null,null);
            assertFalse(after.body().contains("123456"));
            var closed = json.readTree(after.body()).get(0);
            assertEquals(2,closed.get("calendarRevision").asInt());
            assertTrue(closed.get("closed").asBoolean());
            assertEquals(1,closed.get("stale").asInt());
            assertEquals(0,closed.get("comparable").asInt());
            assertEquals("[]",send(stale+"&page=1",null,null).body());
            assertEquals(400,send(stale+"&page=-1",null,null).statusCode());
            String sku = "companies/"+company+"/organization/skus/MEAL";
            String createSku = sku+"?requestId="+UUID.randomUUID();
            String products = "companies/"+company+"/organization/skus";
            String meal = """
                {"effectiveAt":"2026-12-08T10:00:00+08:00","name":"套餐","category":"餐品","onSale":true}
                """;
            assertEquals(400,send(createSku,meal.replace("套餐"," "),csrf()).statusCode());
            assertEquals(201,send(createSku,meal,csrf()).statusCode());
            assertEquals(201,send(createSku,meal,csrf()).statusCode());
            assertEquals(409,send(createSku,meal.replace("套餐","改名"),csrf()).statusCode());
            assertEquals(409,send(sku+"?requestId="+UUID.randomUUID(),meal,csrf()).statusCode());
            assertEquals(201,send(sku+"?requestId="+UUID.randomUUID(),
                meal.replace("10:00","19:00").replace("true","false"),csrf()).statusCode());
            var items = json.readTree(send(products+"?q=meal",null,null).body());
            assertEquals(1,items.size());
            assertEquals("MEAL",items.get(0).get("code").asString());
            assertFalse(items.get(0).get("onSale").asBoolean());
            assertEquals("[]",send(products+"?q=meal&page=1",null,null).body());
            assertEquals(400,send(products+"?page=-1",null,null).statusCode());
            assertTrue(send("companies/"+company+"/organization/stale-windows",null,null).body().contains("test-lunch"));
            var revisions = json.readTree(send(sku,null,null).body());
            assertEquals(2,revisions.size());
            assertFalse(revisions.get(0).get("onSale").asBoolean());
            assertTrue(revisions.get(1).get("onSale").asBoolean());
            assertEquals(409, send(stores,data.replace("North","South"),csrf()).statusCode());
            assertEquals(0, json.readTree(send("companies/" + company + "/scope",null,null).body())
                    .get("stores").size());
            try (var revoke = db.createStatement()) {
                revoke.executeUpdate("""
                    update tw.member set role='ANALYST' where account_id=(
                        select account_id from tw.account where login='orgadmin')
                    """);
            }
            assertEquals(403,send(path,null,null).statusCode());
            assertEquals(403,send(directory,null,null).statusCode());
            assertEquals(403,send(start,date,csrf()).statusCode());
            assertEquals(403, send(path, data, csrf()).statusCode());
            assertEquals(403,send(calendar,null,null).statusCode());
            assertEquals(403,send(stale,null,null).statusCode());
            assertEquals(403,send(ready,null,null).statusCode());
            assertEquals(403,send(sources,null,null).statusCode());
            assertEquals(403,send(sources,firstSource,csrf()).statusCode());
            assertEquals(403,send(calendarChange,shift,csrf()).statusCode());
            assertEquals(403,send(products,null,null).statusCode());
            assertEquals(403,send(createSku,meal,csrf()).statusCode());
        }
    }

    @Test
    void membershipAndSwitch() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        String first = "a0000000-0000-0000-0000-000000000001";
        String second = "b0000000-0000-0000-0000-000000000002";
        String route = "session/companies/";
        String scope = "companies/" + first + "/scope";
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = db.prepareStatement("insert into tw.account(login,password_hash) values ('reader',?)");
             var seed = db.createStatement()) {
            add.setString(1,encoder.encode(password));
            add.executeUpdate();
            seed.executeUpdate("""
                insert into tw.member(tenant_id,account_id,role)
                select tenant_id,account_id,'HQ' from tw.tenant cross join tw.account
                where login='reader' and name in ('甲企业','乙企业')
                """);
            seed.executeUpdate("""
                insert into tw.region_grant select tenant_id,account_id,region_id
                from tw.region cross join tw.account where code='E' and login='reader'
                and tenant_id='a0000000-0000-0000-0000-000000000001'
                """);
            seed.executeUpdate("""
                insert into tw.store_grant select tenant_id,account_id,store_id
                from tw.store cross join tw.account where code='A' and login='reader'
                and tenant_id='b0000000-0000-0000-0000-000000000002'
                """);
            assertEquals(204, send("login","username=reader&password=" + password,csrf()).statusCode());
            var json = new JsonMapper();
            assertEquals(2, json.readTree(send("companies",null,null).body()).size());
            assertEquals(403, send(scope,null,null).statusCode());
            var a = json.readTree(send(route+first,"",csrf()).body()).get("stores");
            assertEquals(2, a.size());
            assertEquals("A", a.get(0).get("code").asString());
            assertEquals("B", a.get(1).get("code").asString());
            String overview = "companies/"+first+"/overview";
            String daily = overview+"/daily?day=2026-12-08&store=";
            var unknown = send(daily+a.get(0).get("id").asString(),null,null);
            assertEquals(200,unknown.statusCode());
            assertEquals("UNKNOWN_START",json.readTree(unknown.body()).get("status").asString());
            assertEquals(404,send(daily+UUID.randomUUID(),null,null).statusCode());
            String windows = overview+"/windows";
            var published = send(windows+"?day=2026-12-08",null,null);
            assertEquals(200,published.statusCode());
            var options = json.readTree(published.body()).get("windows");
            assertEquals(3,options.size());
            assertEquals("demo",options.get(0).get("source").asString());
            assertEquals(2,options.get(0).get("stores").asInt());
            assertEquals("correction",options.get(1).get("source").asString());
            assertEquals("refund",options.get(2).get("source").asString());
            assertFalse(published.body().contains("amounts"));
            var only = windows+"?store="+a.get(1).get("id").asString();
            assertEquals(0,json.readTree(send(only+"&q=ref",null,null).body()).get("windows").size());
            assertEquals(2,json.readTree(send(only,null,null).body()).get("windows").size());
            assertEquals(404,send(windows+"?store="+UUID.randomUUID(),null,null).statusCode());
            assertEquals(400,send(windows+"?page=-1",null,null).statusCode());
            assertEquals(400,send(windows+"?q=%25",null,null).statusCode());
            assertEquals(0,json.readTree(send(windows+"?page=1",null,null).body()).get("windows").size());
            var report = send(overview,null,null);
            assertEquals(200,report.statusCode(),report.body());
            var data = json.readTree(report.body());
            assertEquals("2026-12-08",data.get("day").asString());
            var directory = json.readTree(send("companies/"+first+"/metrics",null,null).body());
            assertEquals(data.get("definition"),directory.get("definition"));
            assertEquals(9,directory.get("metrics").size());
            assertEquals(1,data.get("comparable").asInt());
            assertEquals("-700.00",data.get("difference").asString());
            assertEquals("-35.71",data.get("percent").asString());
            assertEquals("1260.00",data.get("currentTrend").get(12).asString());
            assertEquals("1960.00",data.get("baseline").get("net").asString());
            assertEquals(2,data.get("rows").size());
            assertEquals(1,data.get("rows").get(1).get("current").get("received").asInt());
            var datasets = data.get("rows").get(1).get("current").get("coverage").asString();
            assertTrue(datasets.contains("退款齐片待入账"), datasets);
            assertTrue(datasets.contains("商品行仅到 1/2"), datasets);
            assertFalse(data.toString().contains("checkedFen"));
            String inquiries = "companies/"+first+"/inquiries";
            String open = """
                {"trace":"%s","store":"%s"}
                """.formatted(data.get("trace").asString(),a.get(0).get("id").asString());
            assertEquals(403,send(inquiries,open,null).statusCode());
            var created = send(inquiries,open,csrf());
            assertEquals(201,created.statusCode(),created.body());
            var query = json.readTree(created.body());
            assertEquals("ready",query.get("state").asString());
            String id = query.get("id").asString();
            String saved = inquiries+"/"+id;
            assertEquals(query,json.readTree(send(saved,null,null).body()));
            var coverage = json.readTree(send(saved+"/evidence/coverage",null,null).body());
            assertEquals("1/1",coverage.get("facts").get(0).get("value").asString());
            var comparison = json.readTree(send(saved+"/evidence/compare",null,null).body()).get("facts");
            assertEquals("-700.00",comparison.get(0).get("value").asString());
            assertEquals("-600.00",comparison.get(1).get("value").asString());
            assertEquals("100.00",comparison.get(2).get("value").asString());
            assertTrue(send(saved+"/evidence/breakdown",null,null).body().contains("-480.00"));
            var stock = send(saved+"/evidence/transactions",null,null).body();
            assertTrue(stock.contains("变化 -8"));
            assertTrue(stock.contains("缺货，上周 14 → 本期 0，变化 -14"));
            assertTrue(stock.contains("原支付 2026-12-07"));
            assertFalse(stock.contains("A-2026-12-07-1"));
            assertEquals(200,send(saved+"/evidence/review",null,null).statusCode());
            assertEquals(404,send(saved+"/evidence/compare?position=2",null,null).statusCode());
            assertEquals(400,send(saved+"/evidence/export",null,null).statusCode());
            var answer = saved+"/answer";
            var ask = "{\"question\":\"shortage\"}";
            assertEquals(403,send(answer,ask,null).statusCode());
            assertEquals(404,send(answer,ask.replace("}",",\"store\":\""+a.get(1).get("id").asString()+"\"}"),csrf()).statusCode());
            var card = json.readTree(send(answer,ask,csrf()).body());
            assertEquals("not_configured",card.get("trace").get("status").asString());
            assertEquals("-700.00",card.get("facts").get("compare.0.net").get("value").asString());
            assertEquals(card,json.readTree(send(answer,null,null).body()));
            assertEquals(409,send(answer,ask,csrf()).statusCode());
            String early = inquiries+"/"+json.readTree(send(inquiries,open,csrf()).body()).get("id").asString()+"/answer";
            assertEquals(403,send(early+"/cancel","{}",null).statusCode());
            assertEquals(204,send(early+"/cancel","{}",csrf()).statusCode());
            assertEquals(204,send(early+"/cancel","{}",csrf()).statusCode());
            var stopped = json.readTree(send(early,ask,csrf()).body());
            assertEquals("cancelled",stopped.get("trace").get("status").asString());
            assertEquals(0,stopped.get("trace").get("requests").asInt());
            assertTrue(stopped.get("trace").get("refs").isEmpty());
            assertEquals(stopped,json.readTree(send(early,null,null).body()));
            assertEquals(409,send(answer+"/cancel","{}",csrf()).statusCode());
            assertEquals(card,json.readTree(send(answer,null,null).body()));
            String follow = open.replace("{","{\"previous\":\""+id+"\",");
            assertEquals(201,send(inquiries,follow,csrf()).statusCode());
            var storeA = a.get(0).get("id").asString();
            var storeB = a.get(1).get("id").asString();
            focusedInquiry(inquiries,open,follow,storeA,storeB);
            assertEquals(409,send(inquiries,follow.replace(storeA,storeB),csrf()).statusCode());
            var gap = json.readTree(send(inquiries,open.replace(storeA,storeB),csrf()).body());
            assertEquals("gap",gap.get("state").asString());
            var gapCard = json.readTree(send(inquiries+"/"+gap.get("id").asString()+"/answer",ask,csrf()).body());
            assertEquals("gap",gapCard.get("trace").get("status").asString());
            assertEquals(0,gapCard.get("trace").get("requests").asInt());
            assertFalse(gapCard.get("facts").has("compare.0.net"));
            String partial = inquiries+"/"+gap.get("id").asString()+"/evidence/";
            assertEquals(409,send(partial+"compare",null,null).statusCode());
            assertTrue(send(partial+"coverage",null,null).body().contains("订单仅到 1/2"));
            var refundReport = json.readTree(send(overview+"?source=refund&store="+storeA,null,null).body());
            String newTrace = open.replace(data.get("trace").asString(),refundReport.get("trace").asString());
            var refundScope = json.readTree(send(inquiries,newTrace,csrf()).body());
            String refundPath = inquiries+"/"+refundScope.get("id").asString()+"/evidence/";
            assertTrue(send(refundPath+"compare",null,null).body().contains("500.00"));
            assertTrue(send(refundPath+"transactions",null,null).body().contains("25 笔"));
            assertEquals(404,send(inquiries,open.replace(storeA,UUID.randomUUID().toString()),csrf()).statusCode());
            var shop = data.get("rows").get(0);
            assertTrue(data.get("rows").get(1).get("alert").isNull());
            assertEquals("active",shop.get("alert").get("conclusion").asString());
            String history = "companies/"+first+"/declines/"+shop.get("alert").get("id").asString()+"/evidence";
            var frozen = json.readTree(send(history,null,null).body()).get(0);
            assertEquals("1260.00",frozen.get("net").asString());
            assertEquals("1960.00",frozen.get("priorNet").asString());
            assertEquals(100,frozen.get("priorOrders").asInt());
            assertEquals(2000,frozen.get("dropBps").asInt());
            assertEquals(shop.get("current").get("version"),frozen.get("current"));
            assertEquals(shop.get("baseline").get("version"),frozen.get("baseline"));
            assertEquals(400,send(history+"?before=1",null,null).statusCode());
            String evidence = "companies/"+first+"/stores/"+shop.get("store").get("id").asString()+"/";
            String pair = "?current="+shop.get("current").get("version").asString()
                +"&baseline="+shop.get("baseline").get("version").asString();
            String investigation = evidence+"investigation"+pair;
            var detail = send(investigation,null,null);
            assertEquals(200,detail.statusCode(),detail.body());
            var findings = json.readTree(detail.body());
            assertEquals("-600.00",findings.get("paidChange").asString());
            assertEquals("100.00",findings.get("refundChange").asString());
            assertEquals("RICE",findings.get("selected").asString());
            var segments = findings.get("segments");
            assertEquals(3,segments.size());
            assertEquals("-8",segments.get(0).get("change").asString());
            assertEquals(1800,segments.get(1).get("start").asInt());
            assertEquals(4200,segments.get(1).get("end").asInt());
            assertEquals("缺货",segments.get(1).get("state").asString());
            assertEquals("-14",segments.get(1).get("change").asString());
            assertEquals("-2",segments.get(2).get("change").asString());
            assertEquals(404,send(investigation.replace(shop.get("baseline").get("version").asString(),
                data.get("rows").get(1).get("baseline").get("version").asString()),null,null).statusCode());
            String events = evidence+"events"+pair+"&kind=";
            String slice = events+"line&sku=RICE&from=1800&until=4200";
            assertEquals(14,json.readTree(send(slice+"&prior=true",null,null).body()).get("events").size());
            assertEquals(0,json.readTree(send(slice,null,null).body()).get("events").size());
            assertEquals(400,send(events+"payment&page=-1",null,null).statusCode());
            var payments = json.readTree(send(events+"payment&page=3",null,null).body());
            assertEquals(10,payments.get("events").size());
            assertFalse(payments.get("more").asBoolean());
            var refunds = json.readTree(send(events+"refund",null,null).body()).get("events");
            assertEquals(3,refunds.size());
            assertTrue(refunds.get(2).get("original").asString().startsWith("2026-12-07"));
            String onlyB = overview+"?store="+a.get(1).get("id").asString();
            assertTrue(json.readTree(send(onlyB,null,null).body()).get("difference").isNull());
            assertEquals(404,send(overview+"?store="+UUID.randomUUID(),null,null).statusCode());
            assertEquals(400,send(overview+"?start=21:00",null,null).statusCode());
            assertEquals(400,send(overview+"?start=18:00:00.1",null,null).statusCode());
            assertEquals(400,send(overview+"?start=23:00&end=00:00:01",null,null).statusCode());
            var exact = send(overview+"?day=2026-12-08&start=18:00:30&end=20:00:30",null,null);
            assertEquals(200,exact.statusCode());
            assertEquals("18:00:30",json.readTree(exact.body()).get("start").asString());
            assertEquals(0,json.readTree(exact.body()).get("comparable").asInt());
            assertEquals(200,send(overview+"?start=22:00&end=00:00",null,null).statusCode());
            var ongoing = json.readTree(send(overview+"?source=none&start=00:00&end=00:00",null,null).body());
            assertEquals("ongoing",ongoing.get("phase").asString());
            assertEquals(0,ongoing.get("comparable").asInt());
            var future = json.readTree(send(overview+"?day=2099-12-08",null,null).body());
            assertEquals("scheduled",future.get("phase").asString());
            assertTrue(future.get("current").isNull());
            assertEquals(403, send(route+UUID.randomUUID(),"",csrf()).statusCode());
            assertEquals(200, send(scope,null,null).statusCode());
            var b = json.readTree(send(route+second,"",csrf()).body()).get("stores");
            assertEquals(403,send(saved,null,null).statusCode());
            assertEquals(403,send(answer,null,null).statusCode());
            assertEquals(404,send(answer.replace(first,second),null,null).statusCode());
            assertEquals(403,send(saved+"/evidence/compare",null,null).statusCode());
            assertEquals(404,send(saved.replace(first,second)+"/evidence/compare",null,null).statusCode());
            assertEquals(404,send(saved.replace(first,second),null,null).statusCode());
            assertEquals(404,send(inquiries.replace(first,second),open,csrf()).statusCode());
            assertEquals(403,send(history,null,null).statusCode());
            assertEquals(404,send(history.replace(first,second),null,null).statusCode());
            assertEquals(1, b.size());
            assertNotEquals(a.get(0).get("id"),b.get(0).get("id"));
            assertEquals(403,send(overview,null,null).statusCode());
            assertEquals(403,send(windows,null,null).statusCode());
            assertEquals(0,json.readTree(send(windows.replace(first,second)+"?q=ref",null,null).body())
                .get("windows").size());
            assertEquals(403, send(scope,null,null).statusCode());
            seed.executeUpdate("""
                update tw.member set active=false where tenant_id='b0000000-0000-0000-0000-000000000002'
                and account_id=(select account_id from tw.account where login='reader')
                """);
            assertEquals(403, send("companies/"+second+"/scope",null,null).statusCode());
            assertEquals(1, json.readTree(send("companies",null,null).body()).size());
            assertEquals(200, send(route+first,"",csrf()).statusCode());
            seed.executeUpdate("""
                delete from tw.region_grant where account_id=(select account_id from tw.account where login='reader')
                """);
            assertEquals(0, json.readTree(send(scope,null,null).body()).get("stores").size());
            assertEquals(404,send(onlyB,null,null).statusCode());
            assertEquals(404,send(only,null,null).statusCode());
            assertEquals(0,json.readTree(send(windows,null,null).body()).get("windows").size());
            assertEquals(404,send(investigation,null,null).statusCode());
            assertEquals(404,send(slice,null,null).statusCode());
            assertEquals(0,json.readTree(send(overview,null,null).body()).get("rows").size());
        }
    }

    @Test
    void platformOnlyProvisioning() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        try (var db = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "")) {
            PlatformSetup.createInitial(db, "operator", password);
            assertThrows(IllegalStateException.class,
                () -> PlatformSetup.createInitial(db, "another", password));
            assertEquals(204, send("login", "username=operator&password=" + password, csrf()).statusCode());
            String path = "platform/tenants";
            String form = """
                {"name":"Company","login":"owner","password":"%s"}
                """.formatted(password);
            assertEquals(400, send(path, form.replace(password, "short"), csrf()).statusCode());
            var created = send(path, form, csrf());
            assertEquals(201, created.statusCode());
            var id = UUID.fromString(new JsonMapper().readTree(created.body()).get("tenantId").asString());
            assertEquals(409, send(path, form, csrf()).statusCode());
            assertEquals(404, send(path + "/" + UUID.randomUUID() + "/disable", "", csrf()).statusCode());
            String disable = path + "/" + id + "/disable";
            assertEquals(204, send(disable, "", csrf()).statusCode());
            assertEquals(204, send(disable, "", csrf()).statusCode());
            assertEquals(204, send("logout", "", csrf()).statusCode());
            assertEquals(204, send("login", "username=owner&password=" + password, csrf()).statusCode());
            assertEquals(403, send(path, form, csrf()).statusCode());
            assertEquals(403, send(disable, "", csrf()).statusCode());
            try (var query = db.prepareStatement("""
                select active,(select count(*) from tw.audit where tenant_id=t.tenant_id),
                    (select count(*) from tw.member where tenant_id=t.tenant_id and role='ADMIN')
                from tw.tenant t where tenant_id=?
                """)) {
                query.setObject(1, id);
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    assertFalse(rows.getBoolean(1));
                    assertEquals(3, rows.getInt(2));
                    assertEquals(1, rows.getInt(3));
                }
            }
        }
    }

    @Test
    void sessionLifecycle() throws Exception {
        assertEquals("isolated", System.getenv("TW_TEST_CLUSTER"));
        try (var admin = DriverManager.getConnection(System.getenv("TW_JDBC_URL"), "tw_migrate", "");
             var add = admin.prepareStatement("insert into tw.account(login,password_hash) values ('tester',?)")) {
            add.setString(1, encoder.encode(password));
            add.executeUpdate();
            var form = "username=tester&password=" + password;
            assertEquals(401, send("session", null, null).statusCode());
            assertEquals(403, send("login", form, null).statusCode());
            var token = csrf();
            var original = cookie();
            assertEquals(401, send("login", form + "x", token).statusCode());
            assertEquals(204, send("login", form, token).statusCode());
            assertFalse(original.equals(cookie()));
            var session = send("session", null, null);
            assertEquals(200, session.statusCode());
            var info = new JsonMapper().readTree(session.body());
            assertEquals("tester", info.get("login").asString());
            assertTrue(info.has("accountId"));
            assertEquals(2,info.size());
            assertEquals(403, send("logout", "", token).statusCode());
            assertEquals(204, send("logout", "", csrf()).statusCode());
            assertEquals(401, send("session", null, null).statusCode());
            assertEquals(204, send("login", form, csrf()).statusCode());
            try (var disable = admin.createStatement()) {
                disable.executeUpdate("update tw.account set active=false where login='tester'");
            }
            assertEquals(401, send("session", null, null).statusCode());
            assertEquals(401, send("login", form, csrf()).statusCode());
        }
    }

    private void focusedInquiry(String inquiries, String open, String follow, String storeA, String storeB) throws Exception {
        var json = new JsonMapper();
        String focus = "\"selection\":{\"sku\":\"OTHER\",\"from\":1800,\"until\":4200},";
        String selected = open.replace("{","{"+focus);
        var response = send(inquiries,selected,csrf());
        assertEquals(201,response.statusCode(),response.body());
        var inquiry = json.readTree(response.body());
        String path = inquiries+"/"+inquiry.get("id").asString()+"/evidence/";
        var sales = send(path+"transactions",null,null).body();
        assertTrue(sales.contains("未知，上周 40 → 本期 34，变化 -6"),sales);
        assertTrue(sales.contains("OTHER") && sales.contains("stock_gap") && !sales.contains("segment_2"));
        assertTrue(sales.contains("原支付 2026-12-07"));
        var amount = send(path+"breakdown",null,null).body();
        assertTrue(amount.contains("-120.00") && !amount.contains("-480.00"),amount);
        var selection = inquiry.get("scope").get("selection");
        assertEquals("OTHER",selection.get("sku").asString());
        assertEquals(1800,selection.get("from").asInt());
        assertEquals(4200,selection.get("until").asInt());
        String same = selected.replaceFirst("\\{","{\"previous\":\""+inquiry.get("id").asString()+"\",");
        assertEquals(201,send(inquiries,same,csrf()).statusCode());
        assertEquals(409,send(inquiries,same.replace("OTHER","RICE"),csrf()).statusCode());
        assertEquals(409,send(inquiries,same.replace(":1800",":1801"),csrf()).statusCode());
        assertEquals(409,send(inquiries,follow.replace("{","{"+focus),csrf()).statusCode());
        assertEquals(404,send(inquiries,selected.replace("OTHER","unknown"),csrf()).statusCode());
        assertEquals(409,send(inquiries,selected.replace(storeA,storeB),csrf()).statusCode());
        assertEquals(400,send(inquiries,selected.replace(",\"store\":\""+storeA+"\"",""),csrf()).statusCode());
        for (String invalid : java.util.List.of("-1","0.5","4200","4201")) {
            assertEquals(400,send(inquiries,selected.replace(":1800",":"+invalid),csrf()).statusCode());
        }
        assertEquals(400,send(inquiries,selected.replace(":4200",":7201"),csrf()).statusCode());
        var sliced = json.readTree(send(inquiries,selected.replace("OTHER","RICE")
            .replace(":1800",":1799").replace(":4200",":1860"),csrf()).body());
        String detail = inquiries+"/"+sliced.get("id").asString()+"/evidence/transactions";
        var split = send(detail,null,null).body();
        assertTrue(split.contains("1799–1800 秒，有货，上周 0 → 本期 0"));
        assertTrue(split.contains("1800–1860 秒，缺货，上周 1 → 本期 0"));
        assertEquals(400,send(inquiries,selected.replace(",\"from\":1800",""),csrf()).statusCode());
    }

}
