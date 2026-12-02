-- 【14天精读 · Day 8】分布式公平限流队列 —— 队头窗口原子校验、僵尸清理与出队脚本
--
-- 1. 本文件职责：
--    在 Redis 服务端单线程原子上下文中完成三件事：
--    (1) 扫描排队 ZSET 队头，顺手清理已失活的僵尸成员；
--    (2) 计算目标请求 requestId 在「存活队列」中的真实 0-based 排名 liveRank，判断是否落入 [0, maxRank) 放行窗口；
--    (3) 命中窗口时，读出原始 score 并原子执行 ZREM + DEL entry，返回 {1, score}；未命中则返回 {0}。
--
-- 2. 上下游调用链：
--    - 上游加载：FairDistributedRateLimiter 构造时从 classpath 读取本脚本缓存为 claimLua；
--    - 运行调用：FairDistributedRateLimiter#tryAcquireIfReady -> claimIfReady(requestId, avail)，
--      通过 Redisson RScript.eval(READ_WRITE, StringCodec.INSTANCE) 执行；
--    - 下游承接：Java 侧收到 {1, score} 后去抢占 RPermitExpirableSemaphore；
--      若并发竞态下 permit 已被抢空，Java 侧用这里返回的原始 score 重新 ZADD 归位，保证公平不插队。
--
-- 3. 高并发痛点与设计取舍（面试核心）：
--    - 为何必须用 Lua 原子执行？
--      如果把「ZRANGE 查队头 -> EXISTS 判活 -> ZREM 清僵尸 -> ZSCORE -> ZREM 出队」拆成多次 Java 往返，
--      不仅 RTT 成倍增加，还会出现 TOCTOU 竞态（多个节点看到过期排名或把刚过期的僵尸反复判活）。
--    - 为何要多扫 slack = 16 个槽位？
--      若某台 Pod OOM/kill -9 导致一批排队请求失联，它们的 entry Key 到期消失但 ZSET 成员仍滞留队头。
--      如果只查 ZRANGE 0 (maxRank - 1)，当队头全被僵尸占满时，存活请求根本进不了窗口，单次调用无法放行。
--      额外多拉 slack = 16 个成员，单次执行即可跨过最多 16 个僵尸、原地 ZREM 清理并把后面的存活请求推进窗口；
--      同时把 slack 封顶在常数 16 而不是全表扫描，避免超长队列阻塞 Redis 主线程。
--    - 为何返回原始 score？
--      本脚本只做「队头资格出队」，未扣减 Redisson 信号量；Java 侧抢 permit 失败后需凭原 score 重入队守住原位次。
--
-- 4. 局限边界：
--    - 僵尸密集超限：若队头连续僵尸超过 maxRank + 16 个，本次仅清理本批僵尸并返回 {0}，
--      由后续轮询或广播通知分摊多轮渐进清完（以小步快跑换取 Redis 低延迟）。
--    - Redis Cluster 跨槽限制：脚本仅在 KEYS[1] 声明了 queueKey，内部通过 entryPrefix .. member 动态拼接 Key
--      执行 EXISTS/DEL；单机/主从/哨兵完全正常，若部署 Redis Cluster 需改造为同 slot 的 {hash_tag} 方案。
--    - 两阶段非全原子：ZSET 出队与信号量扣减分属两步，依赖 Java 侧的重入队 + 终态回滚闭环补偿。
--
-- 当请求位于允许的队头窗口内时，进行出队 claim；同时清理过期僵尸条目
-- KEYS[1]: 队列 ZSET Key（格式如 rag:global:chat:queue）
-- ARGV[1]: 请求 ID（雪花 ID 字符串，对应 ZSET member）
-- ARGV[2]: 最大可进入的 rank（即当前查到的可用许可数 availablePermits）
-- ARGV[3]: entry 存活标记 Key 前缀（Java 侧在 ZADD 之前已 set with TTL，缺失即视为僵尸）
local queueKey = KEYS[1]
local requestId = ARGV[1]
local maxRank = tonumber(ARGV[2])
local entryPrefix = ARGV[3]

-- 取头部窗口 + 额外 slack：slack 用于在僵尸密集时尽量推进存活条目至 maxRank 之内
-- 注意 ZRANGE 下标为 0-based 闭区间，[0, maxRank + slack - 1] 恰好最多返回 maxRank + slack 条记录
local slack = 16
local headEntries = redis.call('ZRANGE', queueKey, 0, maxRank + slack - 1)

-- liveRank 记录目标 requestId 剔除僵尸后的 0-based 存活排名（-1 表示未出现在本次扫描窗口中）
-- liveCount 统计当前已扫描到的存活请求数量
local liveRank = -1
local liveCount = 0
for i = 1, #headEntries do
    local member = headEntries[i]
    if redis.call('EXISTS', entryPrefix .. member) == 1 then
        if member == requestId then
            -- 先赋值再自增：第 1 个存活成员 liveRank=0，第 k 个存活成员 liveRank=k-1
            liveRank = liveCount
        end
        liveCount = liveCount + 1
    else
        -- 僵尸（Java 侧 entry 标记已 TTL 过期或被显式删除），从队列移除
        -- 惰性清理：借助正常请求的抢占流量顺手摘除死节点残留，无需额外的后台清道夫任务
        redis.call('ZREM', queueKey, member)
    end
end

-- 不在存活队头窗口内（要么不在队列、要么落在 maxRank 之外）
-- 返回单元素数组 {0}，与成功返回 {1, score} 保持统一 LIST 协议，便于 Redisson ReturnType.LIST 解析
if liveRank < 0 or liveRank >= maxRank then return {0} end

-- 获取原始 score（便于必要时按原位次重入队）
-- 必须在 ZREM 之前读取，否则删除后无法还原该请求最初分到的全局单调排队序号
local score = redis.call('ZSCORE', queueKey, requestId)

-- 出队 claim：同步删除 entry 标记，避免后续被自己误判（也提前回收 Redis Key 内存）
-- 若后续 Java 侧抢 permit 失败需要按原 score 重入队，会在 ZADD 前按剩余等待时间重写新的 entry 标记
redis.call('ZREM', queueKey, requestId)
redis.call('DEL', entryPrefix .. requestId)

return {1, score}
