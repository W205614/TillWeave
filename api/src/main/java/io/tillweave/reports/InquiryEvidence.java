package io.tillweave.reports;

import io.tillweave.reports.InquiryFrames.Location;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/companies/{company}/inquiries/{id}/evidence")
class InquiryEvidence {
    enum Tool { coverage, compare, breakdown, transactions, review }
    record Fact(String key, String label, String value, UUID observation, String sku, Investigation.Segment segment) {
        Fact(String key, String label, String value, UUID observation) { this(key,label,value,observation,null,null); }
        Fact(String key, String label, String value) { this(key,label,value,null); }
    }
    record Evidence(UUID inquiry, Tool tool, int position, InquiryFrames.Scope scope, List<Fact> facts) {}
    private final Inquiries inquiries;
    private final Investigation investigation;
    private final Handling handling;
    private final JdbcClient db;

    InquiryEvidence(Inquiries inquiries, Investigation investigation, Handling handling, JdbcClient db) {
        this.inquiries = inquiries;
        this.investigation = investigation;
        this.handling = handling;
        this.db = db;
    }

    @GetMapping("/{tool}")
    @Transactional
    Evidence read(@PathVariable UUID company, @PathVariable UUID id, @PathVariable Tool tool,
                  @RequestParam(defaultValue="0") int position, Principal user, HttpSession session) {
        var inquiry = inquiries.read(company,id,user,session);
        var s = inquiry.scope();
        if (position<0 || position>s.locations().size()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (inquiry.state().equals("expired") || (tool!=Tool.coverage && !inquiry.state().equals("ready"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        var selection = s.selection();
        var rows = s.locations();
        var focus = position==0 ? rows : List.of(rows.get(position-1));
        var facts = new ArrayList<Fact>();
        switch (tool) {
            case coverage -> {
                facts.add(new Fact("eligible","可比门店",focus.stream().filter(Location::comparable).count()+"/"+focus.size()));
                if (selection!=null) {
                    String range = selection.from()==null ? "全时段" :
                        "两期起点后 "+selection.from()+"–"+selection.until()+" 秒";
                    facts.add(new Fact("focus","已选商品 "+selection.sku(),"商品实付为全时段，商品销量限"+range+
                        "。支付、净销售及退款均为全店全时段。"));
                }
                for (var row : focus) {
                    if (!row.comparable()) {
                        facts.add(new Fact("gap_"+facts.size(),row.code()+" 数据状态",
                            "本期"+gap(row.current())+"，上周"+gap(row.baseline())));
                    }
                }
            }
            case compare -> compare(focus,facts);
            case breakdown -> {
                if (focus.size()>1) {
                    for (var row : focus) {
                        facts.add(new Fact("store_"+(facts.size()+1),row.code()+" 净销售变化（元）",
                            change(row.current().amounts().net(),row.baseline().amounts().net())));
                    }
                } else {
                    var result = investigation(company,focus.getFirst(),selection,user,session);
                    if (selection!=null) {
                        var product = result.products().stream().filter(p -> p.sku().equals(selection.sku()))
                            .findFirst().orElseThrow();
                        facts.add(new Fact("selected",product.label()+" · "+product.sku()+" 全时段实付变化（元）",
                            product.change(),null,product.sku(),null));
                        break;
                    }
                    facts.add(new Fact("pending","未分配成交额变化（元）",
                        change(result.pending(),result.baselinePending())));
                    var products = result.products();
                    for (int i=0;i<Math.min(products.size(),10);i++) {
                        var p = products.get(i);
                        facts.add(new Fact("item_"+(i+1),p.label()+" · "+p.sku()+" 实付变化（元）",p.change(),null,p.sku(),null));
                    }
                    if (products.isEmpty()) facts.add(new Fact("no_items","商品贡献","无可分配商品或商品行缺失"));
                    if (products.size()>10) {
                        var other = products.stream().skip(10).map(p->new BigDecimal(p.change()))
                            .reduce(BigDecimal.ZERO,BigDecimal::add);
                        facts.add(new Fact("remaining","其他商品合计变化（元）",other.toPlainString()));
                    }
                }
            }
            case transactions, review -> {
                if (focus.size()!=1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                var row = focus.getFirst();
                if (tool==Tool.transactions) transactions(company,row,selection,user,session,facts);
                else review(company,row,user,session,facts);
            }
        }
        return new Evidence(id,tool,position,s,facts);
    }

    private String gap(InquiryFrames.Period period) {
        if (period==null) return "未发布";
        if (period.coverage()!=null && period.exclusions().contains("incomplete")) return period.coverage();
        if (period.received()<period.expected()) return "订单仅到 "+period.received()+"/"+period.expected();
        if (period.comparable()) return "完整";
        return switch (period.exclusions().getFirst()) {
            case "incomplete" -> "核心数据未齐";
            case "unreconciled_refund" -> "退款待核";
            case "outside_hours" -> "非完整营业时段";
            default -> "营业日待核";
        };
    }

    private String change(String current, String baseline) {
        return new BigDecimal(current).subtract(new BigDecimal(baseline)).toPlainString();
    }

    private void compare(List<Location> rows, List<Fact> facts) {
        var now = Overview.total(rows.stream().map(r -> r.current().amounts()).toList());
        var then = Overview.total(rows.stream().map(r -> r.baseline().amounts()).toList());
        facts.add(new Fact("net","净销售变化（元）",change(now.net(),then.net())));
        facts.add(new Fact("paid","支付变化（元）",change(now.paid(),then.paid())));
        facts.add(new Fact("refund","退款增加额（元）",change(now.refund(),then.refund())));
        facts.add(new Fact("totals","净销售（上周 → 本期，元）",then.net()+" → "+now.net()));
        facts.add(new Fact("receipts","支付（上周 → 本期，元）",then.paid()+" → "+now.paid()));
        facts.add(new Fact("returns","退款（上周 → 本期，元）",then.refund()+" → "+now.refund()));
        facts.add(new Fact("orders","支付订单（上周 → 本期）",then.orders()+" → "+now.orders()));
        facts.add(new Fact("ticket","客单价（上周 → 本期，元）",
            Objects.toString(then.ticket(),"不可用")+" → "+Objects.toString(now.ticket(),"不可用")));
    }

    private Investigation.InvestigationResult investigation(UUID company, Location row, InquiryFrames.Selection selection,
                                                           Principal user, HttpSession session) {
        var result = investigation.investigate(company,row.store(),row.current().version(),
            row.baseline().version(),selection,user,session);
        if (result.stale()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return result;
    }

    private void transactions(UUID company, Location row, InquiryFrames.Selection selection, Principal user,
                              HttpSession session, List<Fact> facts) {
        var result = investigation(company,row,selection,user,session);
        refunds(row.current().version(),"","本期",facts);
        refunds(row.baseline().version(),"prior_","上周",facts);
        String product = result.selected()==null ? "" : result.selected()+" · ";
        if (result.gap()!=null) facts.add(new Fact("stock_gap",product+"库存证据缺口",result.gap(),
            null,result.selected(),null));
        int index = 0;
        for (var part : result.segments()) {
            facts.add(new Fact("segment_"+(++index),product+"分时销量变化（件）",
                "起点后 "+part.start()+"–"+part.end()+" 秒，"+part.state()+"，上周 "+part.baseline()
                +" → 本期 "+part.current()+"，变化 "+part.change(),null,result.selected(),part));
        }
    }

    private void refunds(UUID version, String prefix, String period, List<Fact> facts) {
        int start = facts.size();
        db.sql("""
            select (occurred_at at time zone 'Asia/Shanghai')::date refund_day,
                   (sale_at at time zone 'Asia/Shanghai')::date sale_day,
                   count(*),sum(amount_fen)
            from tw.version_event where version_id=? and kind='refund' and in_window
            group by 1,2 order by 1,2
            """).param(version).query(rs -> {
                facts.add(new Fact(prefix+"refund_day_"+(facts.size()-start+1),period+"全店退款成功日与原支付日",
                    rs.getString(1)+" 退款，原支付 "+Objects.toString(rs.getString(2),"待核")
                    +"，"+rs.getLong(3)+" 笔，"+Overview.yuan(rs.getBigDecimal(4).toBigIntegerExact())+" 元"));
            });
        if (facts.size()==start) facts.add(new Fact(prefix+"no_refunds",period+"全店成功退款","0 笔"));
    }

    private void review(UUID company, Location row, Principal user, HttpSession session, List<Fact> facts) {
        var action = row.action();
        if (action==null || !action.status().equals("RESOLVED")) {
            facts.add(new Fact("no_measure","复盘","尚无已记录措施"));
            return;
        }
        var result = handling.review(company,action.id(),user,session,action.version(),action.revision());
        facts.add(new Fact("effective","措施生效时点",result.effectiveAt().toString()));
        facts.add(new Fact("original","处理时净销售（元）",result.originalNet()));
        observation("day","次日观察",result.nextDay(),facts);
        observation("week","下周同日",result.nextWeek(),facts);
        if (result.firstComplete()!=null) observation("first","首个完整时段",result.firstComplete(),facts);
    }

    private void observation(String key, String label, Handling.Observation value, List<Fact> facts) {
        facts.add(new Fact(key,label,value.start().atZone(Overview.ZONE).toLocalDate()+" · "+
            switch (value.state()) {
                case "complete" -> "净销售 "+value.net()+" 元，变化 "+Objects.toString(value.change(),"不可比");
                case "waiting" -> "等待发布";
                case "before_effective" -> "早于措施生效，不计入";
                case "stale" -> "需要重算";
                default -> "数据不完整或不可比";
            },value.version()));
    }
}
