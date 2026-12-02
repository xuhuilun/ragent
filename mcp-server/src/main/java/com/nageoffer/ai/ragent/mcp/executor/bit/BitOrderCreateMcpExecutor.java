/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.mcp.executor.bit;

import cn.hutool.core.map.MapUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.mcp.config.bit.BitProperties;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.nageoffer.ai.ragent.mcp.dao.entity.CartDO;
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderDO;
import com.nageoffer.ai.ragent.mcp.dao.entity.OrderItemDO;
import com.nageoffer.ai.ragent.mcp.dao.mapper.CartMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.OrderItemMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.OrderMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.ProductSkuMapper;
import com.nageoffer.ai.ragent.mcp.dao.mapper.UserCouponMapper;
import com.nageoffer.ai.ragent.mcp.dao.result.CartLineResult;
import com.nageoffer.ai.ragent.mcp.dao.result.HeldCouponResult;
import com.nageoffer.ai.ragent.mcp.config.McpToolAnnotations;
import com.nageoffer.ai.ragent.mcp.executor.McpToolException;
import com.nageoffer.ai.ragent.mcp.executor.McpToolResults;
import com.nageoffer.ai.ragent.mcp.executor.McpToolSchema;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.nageoffer.ai.ragent.mcp.executor.McpToolSchema.array;
import static com.nageoffer.ai.ragent.mcp.executor.McpToolSchema.integer;
import static com.nageoffer.ai.ragent.mcp.executor.McpToolSchema.string;

/**
 * 【14天精读 · Day 4】电商购物车建单 MCP 执行器（{@code create_order}）：单事务锁行、重算价格、防超卖扣库存与券核销兜住模型幻觉
 * <p>
 * 从购物车下单，一个事务里走完校验、扣库存、核销券、建单、扣减购物车；
 * 金额、库存、券三样全部服务端现算现扣，模型转述的价格和可用性一律不采信。
 * <p>
 * 上下游调用关系：
 * <ul>
 *   <li>注册与发现：{@link #createOrderToolSpecification()} 作为 Spring Bean 自动汇入 {@code McpServerConfig#mcpServer}，
 *       因标注 {@link McpToolAnnotations#WRITE}，在 Agent 侧默认强制触发 HITL 人工确认；</li>
 *   <li>上游调用：用户确认通过后，{@code AgentChatServiceImpl} → {@code McpToolProxy} 携带 {@code _meta["com.nageoffer.ragent/userId"]}
 *       经 {@code /mcp} 调入 {@link #handleCall}；</li>
 *   <li>下游持久层：{@link CartMapper}（{@code FOR UPDATE OF c} 锁购物车行与扣减）、{@link ProductSkuMapper}（条件原子扣库存）、
 *       {@link UserCouponMapper}（查询持券与条件原子核销）、{@link OrderMapper} / {@link OrderItemMapper}（写订单主子表与读历史收货人）；</li>
 *   <li>超时补偿：创建后的订单处于 {@code STATUS_PENDING}（待支付），超时未付由后台 {@code BitOrderReleaser} 自动取消并退回库存与优惠券。</li>
 * </ul>
 * <p>
 * 解决的痛点与设计取舍（如何彻底兜住大模型幻觉与并发风险）：
 * <ul>
 *   <li>绝不信任模型的价格/折扣/库存认知：工具入参 Schema 故意不接收 {@code price}、{@code totalAmount}、{@code discount} 等字段，
 *       只收 {@code skuCode/quantity/couponCode} 与可选收货信息；商品单价、品类别小计、优惠券门槛与实付金额全部在建单事务内从库里现查现算；</li>
 *   <li>为什么锁购物车只锁 {@code t_cart}（{@code FOR UPDATE OF c}）而不锁商品表：锁当前用户的购物车行能串行化同一用户并发重放建单，
 *       避免购物车被扣穿；不锁 {@code t_product_sku} 则避免全站买家抢购同一热销 SKU 时在读阶段排大队，高并发防超卖交给后续原子 SQL
 *       {@code UPDATE t_product_sku SET stock = stock - ? WHERE status = '在售' AND stock >= ?} 靠受影响行数兜底；</li>
 *   <li>为什么业务拒绝路径也必须手动 {@code status.setRollbackOnly()}：{@link TransactionTemplate} 只在抛出未捕获运行异常时自动回滚，
 *       而本执行器为给模型返回可读的业务拒因（库存刚被抢光、券刚被用掉），会正常返回 {@code CallToolResult(isError=true)}；
 *       若不显式标记 {@code setRollbackOnly()}，前面已经执行完的扣库存或插订单 SQL 会随事务正常提交，酿成库存/脏单泄漏；</li>
 *   <li>脱敏防回填设计：查询工具吐给模型的手机号与地址都是打码值，Schema 说明明确要求不传即沿用历史明文，回执中也继续对沿用的历史项打码。</li>
 * </ul>
 * <p>
 * 安全、并发与事务边界：
 * <ul>
 *   <li>身份隔离边界：严格从带外 {@code _meta} 读取 {@code userId}，缺失直接拒绝（绝不降级成按 null 查询），所有 SQL 均强绑 {@code userId} 防越权；</li>
 *   <li>强一致事务边界：整个 {@link #placeOrder} 包裹在单次 {@link TransactionTemplate} 事务内，库存、订单、优惠券、购物车四表要么同成要么全回滚；</li>
 *   <li>资金安全边界：下单仅占库存、建待支付单，绝不自动扣款，支付拆分为独立写工具二次确认。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BitOrderCreateMcpExecutor {

    private static final String TOOL_ID = "create_order";

    private final CartMapper cartMapper;
    private final ProductSkuMapper productSkuMapper;
    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final UserCouponMapper userCouponMapper;
    // 编程式事务模板：精确包裹建单 6 步，配合 status.setRollbackOnly() 在返回业务拒绝对象时同样触发整单回滚
    private final TransactionTemplate bitTransactionTemplate;
    private final BitProperties bitProperties;

    @Bean
    public McpServerFeatures.SyncToolSpecification createOrderToolSpecification() {
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(buildTool())
                .callHandler((exchange, request) -> handleCall(request))
                .build();
    }

    /**
     * ① 定义工具 Schema 与读写注解：
     * <ul>
     *   <li>每个属性上的 {@code .title(...)} 会被 {@code AgentToolCatalog} 提取出来作为前端 HITL 确认卡的中文表单标签；</li>
     *   <li>显式标注 {@link McpToolAnnotations#WRITE}（{@code readOnlyHint=false}），既通过 {@code McpServerConfig} 启动校验，
     *       又让 Agent 侧强制弹出确认卡。</li>
     * </ul>
     */
    private Tool buildTool() {
        JsonSchema inputSchema = McpToolSchema.object()
                .required(array("items", "要购买的商品列表，每项填写 skuCode 和 quantity。"
                        + "数量是本次购买数量，可以少于购物车数量；买全部商品也要逐项列出型号与数量。",
                        McpToolSchema.object()
                                .required(string("skuCode", "商品 SKU 型号，来自购物车查询").title("商品型号"))
                                .required(integer("quantity", "本次购买数量，必须为正整数").title("数量")))
                        .title("商品与数量"))
                .optional(string("couponCode", "要使用的优惠券编码，来自券包查询。能否使用最终由本工具判定，"
                        + "下单前可用券包查询试算")
                        .title("优惠券编码"))
                .optional(string("receiverName", "收货人姓名，不传则沿用该用户最近一笔订单的收货信息（按下单时间取，不论订单状态）")
                        .title("收货人"))
                .optional(string("receiverPhone", "收货手机号，不传则沿用最近一笔订单的。查询返回的手机号是打码的，不要拿打码值回填")
                        .title("收货手机号"))
                .optional(string("receiverAddress", "完整收货地址，要到门牌号，不传则沿用最近一笔订单的。"
                        + "查询返回的地址只到区级，不要拿它拼出「完整」地址")
                        .title("收货地址"))
                .build();

        return Tool.builder()
                .name(TOOL_ID)
                .description("用当前登录用户购物车里的商品创建订单，下单后为待支付状态，不会自动支付，支付需另行调用支付工具。"
                        + "下单会占用库存并核销所选优惠券，最终单价、优惠与应付以本工具返回的为准。"
                        + "按 items 中的数量购买，购物车剩余数量保留")
                .inputSchema(inputSchema)
                .annotations(McpToolAnnotations.WRITE)
                .build();
    }

    /**
     * ② 远程调用总入口：强校验 {@code _meta} 身份 → 解析并校验入参格式 → 开启事务建单 → 统一异常脱敏
     */
    private CallToolResult handleCall(CallToolRequest request) {
        long startMs = System.currentTimeMillis();
        // ① 强校验透传身份：userId 只能来自服务端注入的 _meta，取不到立刻拒绝对外，绝不降级成空用户查询
        String userId = McpToolResults.userId(request);
        if (userId == null) {
            return McpToolResults.identityRequired(TOOL_ID);
        }
        try {
            // ② 在开事务前先完成纯内存参数解析与格式校验，非法入参直接抛 McpToolException，不占数据库连接
            Map<String, Object> args = McpToolResults.args(request);
            Map<String, Integer> quantities = parseItems(args.get("items"));
            String couponCode = StrUtil.trimToNull(MapUtil.getStr(args, "couponCode"));
            Receiver input = new Receiver(
                    StrUtil.trimToNull(MapUtil.getStr(args, "receiverName")),
                    StrUtil.trimToNull(MapUtil.getStr(args, "receiverPhone")),
                    StrUtil.trimToNull(MapUtil.getStr(args, "receiverAddress")));

            // ③ 开启编程式数据库事务，把锁购物车、重算金额、扣库存、落单、核销券、扣购物车绑定为一个原子单元
            CallToolResult result = bitTransactionTemplate.execute(
                    status -> placeOrder(status, userId, quantities, couponCode, input));

            log.info("MCP 工具调用完成, toolId={}, 指定商品={}, 用券={}, elapsed={}ms",
                    TOOL_ID, quantities.size(), couponCode != null, System.currentTimeMillis() - startMs);
            return result;
        } catch (Exception e) {
            log.error("MCP 工具调用失败, toolId={}, elapsed={}ms",
                    TOOL_ID, System.currentTimeMillis() - startMs, e);
            // ④ 统一脱敏出口：仅 McpToolException 文案对模型可见，底层 SQL/运行时异常只留在服务端日志
            return McpToolResults.failure("下单", e);
        }
    }

    /**
     * 严格解析并防呆校验 {@code items} 列表，拦截大模型可能传出的小数、负数、超大整数或重复 SKU
     */
    private Map<String, Integer> parseItems(Object value) {
        if (!(value instanceof List<?> items) || items.isEmpty()) {
            throw new McpToolException("请在 items 中逐项填写商品型号和购买数量，订单未创建");
        }
        Map<String, Integer> quantities = new LinkedHashMap<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> fields)
                    || !(fields.get("skuCode") instanceof String code) || StrUtil.isBlank(code)
                    || !(fields.get("quantity") instanceof Number quantity)) {
                throw new McpToolException("每项商品必须填写 skuCode 和正整数 quantity，订单未创建");
            }
            int count;
            try {
                // 为什么用 BigDecimal#intValueExact 而不是直接 quantity.intValue()：
                // 直接 intValue() 会静默截断小数（如把 1.5 当 1）或溢出回绕，intValueExact() 对小数和越界一律严格抛错
                count = new BigDecimal(quantity.toString()).intValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                throw new McpToolException("购买数量必须为正整数且不超过整数范围，订单未创建");
            }
            if (count <= 0) {
                throw new McpToolException("购买数量必须大于 0，订单未创建");
            }
            // 禁止同一 SKU 拆成两条重复传入，防止绕过数量校验或造成订单明细重复行
            if (quantities.putIfAbsent(code.trim(), count) != null) {
                throw new McpToolException("同一商品型号不能重复填写，订单未创建");
            }
        }
        return quantities;
    }

    /**
     * 核心建单事务：六步全在一个事务里，任何一步不成立就整单回滚。
     * <p>
     * 为什么每个业务回绝路径都要显式调 {@code status.setRollbackOnly()}：
     * 这里返回的是普通 {@link CallToolResult} 而非抛异常，Spring 事务不会自动回滚；
     * 前面几步可能已经扣了部分商品库存或插了订单行，不手动回滚就会把半成品脏数据提交进库。
     */
    private CallToolResult placeOrder(TransactionStatus status, String userId,
                                      Map<String, Integer> quantities, String couponCode, Receiver input) {
        // ① 锁定当前用户购物车目标行（SELECT ... FOR UPDATE OF c）并联合查询最新 SKU 单价、在售状态、实时库存与类目；
        // 并一次性校验缺失、车内数量不足、下架与库存不足，避免用户反复重试踩同一个坑
        List<String> skuCodes = new ArrayList<>(quantities.keySet());
        List<CartLineResult> lines = loadLines(userId, skuCodes);
        CallToolResult rejection = checkLines(lines, quantities);
        if (rejection != null) {
            status.setRollbackOnly();
            return rejection;
        }

        // ② 服务端重算金额（彻底兜住模型算术幻觉与过期价格）：
        // 全部使用数据库实时单价 line.getPrice() 与本次购买数 line.getQuantity() 计算商品总额与品类小计
        BigDecimal total = BigDecimal.ZERO;
        Map<String, BigDecimal> categoryAmounts = new LinkedHashMap<>();
        for (CartLineResult line : lines) {
            BigDecimal subtotal = line.getPrice().multiply(BigDecimal.valueOf(line.getQuantity()));
            total = total.add(subtotal);
            categoryAmounts.merge(line.getCategory(), subtotal, BigDecimal::add);
        }

        // ③ 优惠券实时校验与试算：查持券表并调用共享规则引擎 BitCouponRules（与查询工具共用同一套口径），
        // 校验券存在性、有效期、使用状态、满减门槛与品类限制，由服务端算出真实 discount，不信模型宣称的抵扣额
        BigDecimal discount = BigDecimal.ZERO;
        String couponLabel = null;
        if (couponCode != null) {
            HeldCouponResult coupon = userCouponMapper.selectHeldOne(userId, couponCode);
            if (coupon == null) {
                status.setRollbackOnly();
                return BitToolSupport.rejected(String.format("未找到优惠券 %s，先用券包查询确认编码", couponCode));
            }
            BitCouponRules.Verdict verdict = BitCouponRules.judge(coupon, total, categoryAmounts);
            if (!verdict.usable()) {
                status.setRollbackOnly();
                return BitToolSupport.rejected(String.format("%s（%s）%s，订单未创建",
                        coupon.getName(), coupon.getCouponCode(), verdict.reason()));
            }
            discount = verdict.discount();
            couponLabel = String.format("%s（%s），抵扣 %s",
                    coupon.getName(), coupon.getCouponCode(), BitToolSupport.money(discount));
        }

        // ④ 收货信息补齐：模型漏传的字段自动从当前用户最近一笔订单补齐真实明文，三项仍不全则拒单
        Receiver receiver = resolveReceiver(userId, input);
        if (receiver == null) {
            status.setRollbackOnly();
            return BitToolSupport.rejected("没有可用的收货信息，需要收货人、手机号和完整地址，订单未创建");
        }

        // ⑤ 原子条件扣库存（高并发防超卖核心）：
        // 底层 SQL 带 WHERE sku_code = ? AND status = '在售' AND stock >= ?，靠受影响行数判成败；
        // 只要任意一件商品返回 0（说明刚被并发抢光或下架），立刻 setRollbackOnly 回滚前面已经扣掉的所有商品库存
        for (CartLineResult line : lines) {
            int deducted = productSkuMapper.deductStock(line.getSkuCode(), line.getQuantity());
            if (deducted == 0) {
                status.setRollbackOnly();
                return BitToolSupport.rejected(String.format(
                        "%s（%s）的库存刚被买走，本单未创建，请重新查询库存后再试", line.getSkuName(), line.getSkuCode()));
            }
        }

        // ⑥ 落库待支付订单与订单明细（应付金额用 max(0) 兜底防负数）、原子核销优惠券、扣减并清理归零购物车
        String orderNo = IdWorker.getIdStr();
        BigDecimal payAmount = total.subtract(discount).max(BigDecimal.ZERO);
        orderMapper.insert(OrderDO.builder()
                .orderNo(orderNo).userId(userId).status(BitOrderReleaser.STATUS_PENDING)
                .totalAmount(total).discountAmount(discount).payAmount(payAmount)
                .couponCode(couponCode).receiverName(receiver.name())
                .receiverPhone(receiver.phone()).receiverAddress(receiver.address())
                .build());
        for (CartLineResult line : lines) {
            orderItemMapper.insert(OrderItemDO.builder()
                    .orderNo(orderNo).skuCode(line.getSkuCode()).skuName(line.getSkuName())
                    .price(line.getPrice()).quantity(line.getQuantity())
                    .build());
        }

        // 原子核销优惠券（防并发一券多用）：SQL 条件带 status = '未使用'，返回 0 说明刚被另一笔并发单抢用，立即回滚库存与订单
        if (couponCode != null) {
            int used = userCouponMapper.use(orderNo, userId, couponCode);
            if (used == 0) {
                status.setRollbackOnly();
                return BitToolSupport.rejected(String.format(
                        "优惠券 %s 刚被另一笔订单用掉，本单未创建，可以不用券重新下单", couponCode));
            }
        }

        // 扣减已锁定的购物车行：部分购买则保留剩余数量，扣至 0 的行顺手删除保持购物车整洁；
        // 因步骤①已用 FOR UPDATE OF c 锁住这些行，理论上必返回 1，若不为 1 属严重不变量破坏，直接抛异常回滚整单
        for (CartLineResult line : lines) {
            if (cartMapper.deductQuantity(userId, line.getSkuCode(), line.getQuantity()) != 1) {
                throw new IllegalStateException("锁定的购物车行扣减失败");
            }
        }
        List<String> ordered = lines.stream().map(CartLineResult::getSkuCode).toList();
        cartMapper.delete(Wrappers.<CartDO>lambdaQuery()
                .eq(CartDO::getUserId, userId).in(CartDO::getSkuCode, ordered).eq(CartDO::getQuantity, 0));

        log.info("订单已创建, orderNo={}, userId={}, 商品行={}, 合计={}, 优惠={}, 实付={}",
                orderNo, userId, lines.size(), total, discount, payAmount);
        return McpToolResults.success(
                buildReceipt(orderNo, lines, total, discount, payAmount, couponLabel, receiver, input));
    }

    /**
     * 以 {@code FOR UPDATE OF c} 锁定当前用户待买购物车行并关联读取商品表最新价格、库存与状态；
     * 仅锁购物车表 {@code c} 而不锁商品表，既串行化同用户并发建单，又不阻塞其他用户同时购买同一商品。
     */
    private List<CartLineResult> loadLines(String userId, List<String> skuCodes) {
        return cartMapper.selectLinesForUpdate(userId, skuCodes);
    }

    /**
     * 前置可读性校验：商品缺失、车内数量不足、已下架、缺货与库存不足在这里一次说清，
     * 别让用户下单失败三次才知道是同一件商品的问题。
     */
    private CallToolResult checkLines(List<CartLineResult> lines, Map<String, Integer> quantities) {
        List<String> skuCodes = new ArrayList<>(quantities.keySet());
        if (lines.isEmpty()) {
            return BitToolSupport.rejected("购物车里没有这些商品: " + String.join("、", skuCodes));
        }
        List<String> missing = new ArrayList<>(skuCodes);
        lines.forEach(line -> missing.remove(line.getSkuCode()));
        if (!missing.isEmpty()) {
            return BitToolSupport.rejected(String.format(
                    "购物车里没有 %s，本单未创建。可以先加入购物车，或只买车里已有的商品",
                    String.join("、", missing)));
        }
        for (CartLineResult line : lines) {
            int quantity = quantities.get(line.getSkuCode());
            if (line.getQuantity() < quantity) {
                return BitToolSupport.rejected(String.format(
                        "%s（%s）购物车数量不足，要买 %d 件但车里只有 %d 件，本单未创建",
                        line.getSkuName(), line.getSkuCode(), quantity, line.getQuantity()));
            }
            // 注意这里的口径切换：校验完车内数量后把 line.quantity 覆写为“本次购买数量”，
            // 后续库存校验、服务端计价、订单明细入库与购物车扣减均统一按此购买数量执行（允许少于购物车原数量）
            line.setQuantity(quantity);
            if (!"在售".equals(line.getStatus())) {
                return BitToolSupport.rejected(String.format(
                        "%s（%s）已下架，本单未创建。下单可以只选其余商品，不需要先从购物车移除",
                        line.getSkuName(), line.getSkuCode()));
            }
            if (line.getStock() <= 0) {
                return BitToolSupport.rejected(String.format(
                        "%s（%s）已经缺货，本单未创建。下单可以只选其余商品，不需要先从购物车移除",
                        line.getSkuName(), line.getSkuCode()));
            }
            if (line.getStock() < line.getQuantity()) {
                return BitToolSupport.rejected(String.format(
                        "%s（%s）库存不足，要 %d 件但只剩 %d 件，本单未创建。把数量调到 %d 件可以继续下单",
                        line.getSkuName(), line.getSkuCode(), line.getQuantity(), line.getStock(), line.getStock()));
            }
        }
        return null;
    }

    /**
     * 三个收货字段逐项回落到当前用户最近一笔订单：本轮显式传了哪项就用哪项，未传的补历史明文，全齐才放行
     */
    private Receiver resolveReceiver(String userId, Receiver input) {
        if (input.complete()) {
            return input;
        }
        OrderDO history = orderMapper.selectLatestReceiver(userId);
        Receiver last = history == null
                ? new Receiver(null, null, null)
                : new Receiver(history.getReceiverName(), history.getReceiverPhone(),
                        history.getReceiverAddress());
        Receiver merged = new Receiver(
                input.name() != null ? input.name() : last.name(),
                input.phone() != null ? input.phone() : last.phone(),
                input.address() != null ? input.address() : last.address());
        return merged.complete() ? merged : null;
    }

    /**
     * 构造返回给大模型的权威建单回执：列明服务端重算后的订单号、逐项单价小计、优惠、实付及超时自动取消说明
     */
    private String buildReceipt(String orderNo, List<CartLineResult> lines, BigDecimal total, BigDecimal discount,
                                BigDecimal payAmount, String couponLabel, Receiver receiver, Receiver input) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("订单已创建，当前为待支付%n%n订单号: %s%n%n商品明细:%n", orderNo));
        for (CartLineResult line : lines) {
            sb.append(String.format("- %s（%s）×%d，单价 %s，小计 %s%n",
                    line.getSkuName(), line.getSkuCode(), line.getQuantity(), BitToolSupport.money(line.getPrice()),
                    BitToolSupport.money(line.getPrice().multiply(BigDecimal.valueOf(line.getQuantity())))));
        }
        sb.append(String.format("%n商品合计: %s%n", BitToolSupport.money(total)));
        if (couponLabel != null) {
            sb.append(String.format("优惠券: %s%n", couponLabel));
        }
        sb.append(String.format("应付金额: %s%n%n", BitToolSupport.money(payAmount)));

        // 隐私保护：本轮用户自己提供的明文原样回显，从历史订单自动沿用的手机号/地址照旧打码，避免历史隐私泄露进模型上下文
        sb.append(String.format("收货人: %s%n", receiver.name()));
        sb.append(String.format("手机号: %s%n", input.phone() != null
                ? receiver.phone() : BitToolSupport.maskPhone(receiver.phone())));
        sb.append(String.format("收货地址: %s%n", input.address() != null
                ? receiver.address() : BitToolSupport.maskAddress(receiver.address())));
        if (!input.complete()) {
            sb.append("（未填写的收货信息沿用了最近一笔订单）\n");
        }

        sb.append(String.format("%n须在 %d 分钟内完成支付，超时订单会自动取消并退回库存与优惠券。"
                        + "演示环境为模拟支付，不产生真实扣款",
                bitProperties.getPendingOrder().getTimeout().toMinutes()));
        return sb.toString().trim();
    }

    private Object[] concat(String userId, List<String> rest) {
        List<Object> params = new ArrayList<>();
        params.add(userId);
        params.addAll(rest);
        return params.toArray();
    }


    private record Receiver(String name, String phone, String address) {

        boolean complete() {
            return name != null && phone != null && address != null;
        }
    }
}
