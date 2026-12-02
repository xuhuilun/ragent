import * as React from "react";

import { Loading } from "@/components/common/Loading";
import { AgentChatPage } from "@/pages/AgentChatPage";
import { ChatPage } from "@/pages/ChatPage";
import { useEngineStore } from "@/stores/engineStore";

/**
 * 【14天精读 · Day 1】前端引擎分流闸门：按后端系统设置动态切换 Workflow（RAG v3）与 Agent 聊天界面
 *
 * 职责：
 * - 作为 `/chat` 与 `/chat/:sessionId` 路由的统一壳组件，在鉴权通过后拉取系统引擎类型，
 *   决定渲染 `<AgentChatPage />`（ReAct Agent 引擎）还是 `<ChatPage />`（传统 RAG v3 Workflow 引擎）。
 *
 * 上下游调用关系：
 * - 上游：`router.tsx` 将 `/chat` 与 `/chat/:sessionId` 路由包在 `<RequireAuth><EngineGate /></RequireAuth>` 内；
 * - 协作状态：`stores/engineStore.ts` 通过 `getSystemSettings()` 请求 `GET /system/settings` 读取 `engine.type`；
 * - 下游：按 `engineType` 分发到 `<AgentChatPage />`（对接 `/agent/v1/*`）或 `<ChatPage />`（对接 RAG v3 接口）。
 *
 * 痛点与设计取舍：
 * - 单一前端包兼容双引擎：同一路由地址无缝适配后端 `ragent.engine.type=workflow|agent`，用户与路由表无需双份维护；
 * - 为何不在应用根部提前拉配置：`/system/settings` 需要登录态，未登录提前请求会被拦截器重定向回登录页，
 *   所以必须放在 `<RequireAuth>` 内层、等鉴权通过后再触发初始化；
 * - 失败保守回退：`engineStore.initialize()` 捕获所有网络或字段异常并回退为 `"workflow"`，保证页面不会永久卡在 Loading。
 *
 * 安全与并发边界：
 * - 鉴权边界：组件自身不做登录校验，完全依赖外层 `<RequireAuth>`；
 * - 幂等防重：`engineStore.initialize()` 内部以 `if (get().engineType || get().loading) return` 去重，
 *   因此路由参数切换或 React 严格模式双执行 `useEffect` 都只会发一次配置请求。
 */
export function EngineGate() {
  // ① 仅订阅 engineType 与 initialize 两个切片，避免无关状态（如 loading）变化引发多余重渲染
  const engineType = useEngineStore((state) => state.engineType);
  const initialize = useEngineStore((state) => state.initialize);

  // ② 挂载后异步拉取后端 `/system/settings` 中的 `engine.type`；
  // 为什么仍加 `.catch(() => null)`：虽然 engineStore 内部已 try/catch 并回退 workflow，
  // 但在调用侧防御性吞掉未处理的 Promise rejection 可避免极端情况触发全局 unhandledrejection 报错
  React.useEffect(() => {
    initialize().catch(() => null);
  }, [initialize]);

  // ③ 首屏尚未确定引擎类型前先展示全屏 Loading 占位：
  // 为什么不默认先渲染 <ChatPage /> 再切到 <AgentChatPage />：
  // 提前挂载错误页面会发出错误的会话列表请求并引发明显的界面闪烁，等配置落定后再挂载目标页更稳妥
  if (!engineType) {
    return (
      <div className="flex h-screen items-center justify-center bg-white">
        <Loading />
      </div>
    );
  }

  // ④ 严格匹配 `"agent"` 才进入 Agent 界面；其余取值（含 `"workflow"` 及接口失败回退值）统一走传统 RAG v3 页面
  return engineType === "agent" ? <AgentChatPage /> : <ChatPage />;
}
