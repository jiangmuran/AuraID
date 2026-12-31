import type { AuraActionData, AuraActionRequest, Env, UpstreamAdapter } from "../types";

/**
 * Built-in zero-dependency multi-industry demo adapter so anyone cloning AuraID
 * can deploy the reference edge gateway and test all 6 AuraBlock types immediately.
 */
export const mockDemoAdapter: UpstreamAdapter = {
  id: "mock_demo",

  async executeAction(req: AuraActionRequest, _env: Env): Promise<AuraActionData> {
    return {
      action_id: req.action_id,
      title: "实时动态档案 (Demo)",
      subtitle: "匿名边缘演示适配器",
      cache_ttl_sec: 60,
      blocks: [
        {
          type: "metrics",
          items: [
            { label: "状态评分", value: "98.2%", tone: "positive" },
            { label: "信用等级", value: "A+", tone: "accent" },
            { label: "异常预警", value: "0", tone: "positive" },
          ],
        },
        {
          type: "progress",
          title: "周期进度",
          items: [
            { label: "当前阶段完成度", detail: "75% · 第 6 / 8 周", ratio: 0.75, tone: "accent" },
          ],
        },
        {
          type: "table",
          title: "今日日程 / 排班",
          columns: ["时段", "时间", "地点 / 事项", "负责人"],
          rows: [
            ["01", "09:00-10:00", "A301 · 核心研讨", "Alex Lin"],
            ["02", "10:30-11:30", "B105 · 专项演练", "Sam Chen"],
          ],
        },
        {
          type: "timeline",
          title: "近期通行 / 签到记录",
          events: [
            { date: "2026-12-30", title: "正常签到", detail: "东门主通道", tone: "positive" },
            { date: "2026-12-29", title: "正常签到", detail: "东门主通道", tone: "positive" },
          ],
        },
        {
          type: "notice",
          title: "网关适配器提示",
          body: "当前运行在 mock_demo 演示模式。将 ADAPTER_ID 切换为 generic_rest 或接入自定义适配器即可对接任意业务系统。",
          tone: "info",
        },
      ],
    };
  },
};
