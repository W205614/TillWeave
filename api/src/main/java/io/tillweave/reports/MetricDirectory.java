package io.tillweave.reports;

import io.tillweave.identity.TenantAccess;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
class MetricDirectory {
    record Metric(String name, String unit, String formula, String source, String dimensions, String limits) {}
    record Directory(int definition, String zone, List<Metric> metrics) {}

    private static final Directory CURRENT = new Directory(Overview.DEFINITION,Overview.ZONE.getId(),List.of(
        new Metric("净销售额","元","支付成交额 − 成功退款额","支付、退款各自的成功时刻","门店、营业时段",
            "缺少任一来源时不计算。退款待核时保留金额，不参与同店比较。"),
        new Metric("支付成交额","元","成功支付金额之和","支付成功时刻","门店、营业时段",
            "多次支付逐笔入账。完整零笔记为零，缺少分片不能视为零。"),
        new Metric("成功退款额","元","成功退款金额之和","退款成功时刻","门店、营业时段",
            "按正数显示。跨日退款计入退款日，回查原支付时不重复计款。"),
        new Metric("支付订单数","单","按门店、来源和订单号去重计数","支付成功时刻","门店、营业时段",
            "同一订单在窗口内多次支付只计一单。跨窗口查询不得直接累加各窗口订单数。"),
        new Metric("客单价","元/单","支付成交额 ÷ 去重支付订单数","支付成功时刻","门店、营业时段",
            "分母为零时不计算。按可比门店汇总后相除，结果四舍五入到分。"),
        new Metric("净销售变化率","%","（本期净销售额 − 上周净销售额）÷ 上周净销售额 × 100",
            "本期与上周同一营业时段","同店集合",
            "两期使用完全相同的可比门店。基准非正时只列差额，无可比门店时不计算变化。"),
        new Metric("商品实付额","元","对账通过的折后商品行金额之和","订单行、成功支付","门店、商品",
            "不扣未分配退款。跨窗口支付无法按商品分摊时标为待核，保留支付及订单总额。"),
        new Metric("分时销量","份","时段内已对账商品行数量之和","订单行与唯一支付时刻","门店、商品、时段",
            "多笔支付时刻不一致且没有分配依据时，不推断商品所属时段。"),
        new Metric("缺货时段","时间区间","可售库存为零的区间与营业、在售区间的交集",
            "期初可售量、库存变动时刻、上下架记录","门店、商品",
            "仅演示源按连续记录判断。下架时间排除，单次零库存快照不足以判断连续缺货。")
    ));

    private final TenantAccess access;

    MetricDirectory(TenantAccess access) {
        this.access = access;
    }

    @GetMapping("/api/companies/{company}/metrics")
    @Transactional
    Directory list(@PathVariable UUID company, Principal user, HttpSession session) {
        access.current(session,user,company).require("HQ","REGION","MANAGER","ANALYST");
        return CURRENT;
    }
}
