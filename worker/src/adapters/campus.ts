import { sha256Hex } from "../auth";
import { sanitizeText } from "../core/envelope";
import type { AuraActionData, AuraActionRequest, AuraBlock, AuraMetricItem, Env, UpstreamAdapter } from "../types";
import { UpstreamClient } from "../upstream";

function extractRawId(req: AuraActionRequest): string {
  const direct = sanitizeText(req.raw_id);
  if (direct) return direct;
  const eid = sanitizeText(req.entity_id);
  const idx = eid.indexOf(":");
  return idx >= 0 ? eid.slice(idx + 1) : eid;
}

/**
 * Campus Adapter (Strictly Read-Only, Low-Frequency, KV-Cached):
 * Maps live academic JSON endpoints into universal `aura-response/2` blocks.
 * Mobile devices never see raw upstream URLs, cookies, or database columns.
 */
export const campusAdapter: UpstreamAdapter = {
  id: "campus",

  async executeAction(req: AuraActionRequest, env: Env): Promise<AuraActionData> {
    const upstream = new UpstreamClient(env);
    const rawId = extractRawId(req);
    if (!rawId) throw new Error("Missing entity identifier");
    const refCode = sanitizeText(req.params?.ref_code || req.params?.student_no);

    switch (req.action_id) {
      case "student_overview":
        return fetchStudentOverview(rawId, refCode, upstream);
      case "student_exams":
        return fetchStudentExams(rawId, upstream);
      case "student_attendance":
        return fetchStudentAttendance(rawId, refCode, upstream);
      case "student_schedule":
        return fetchStudentSchedule(rawId, refCode, upstream);
      case "teacher_detail":
        return fetchTeacherDetail(rawId, upstream);
      default:
        throw new Error(`Unsupported campus action: ${req.action_id}`);
    }
  },

  async checkUpstreamFingerprint(env: Env): Promise<string | null> {
    if (!env.UPSTREAM_USERNAME || !env.UPSTREAM_PASSWORD) return null;
    const upstream = new UpstreamClient(env);
    const studentsRes = await upstream.fetchJson<any>("/api/get-students.php");
    const rows: any[] = Array.isArray(studentsRes?.data)
      ? studentsRes.data
      : Array.isArray(studentsRes?.students)
        ? studentsRes.students
        : [];
    const lines = rows
      .map((r) => `${r.student_id ?? r.id}:${r.st_status ?? ""}:${r.attached_file ?? r.student_photo ?? ""}:${r.updated_at ?? ""}`)
      .sort()
      .join("\n");
    return sha256Hex(new TextEncoder().encode(lines));
  },
};

async function fetchStudentOverview(
  studentId: string,
  studentNo: string,
  upstream: UpstreamClient
): Promise<AuraActionData> {
  // Only 2 lightweight read-only calls, cached 10 min in edge KV
  const [attRes, reportRes] = await Promise.allSettled([
    upstream.fetchJson<any>(
      `/ajax/attendance_list_student_report.php?student_id=${encodeURIComponent(studentId)}&student_no=${encodeURIComponent(studentNo)}`
    ),
    upstream.fetchJson<any>(`/get_student_report_data.php?student_id=${encodeURIComponent(studentId)}`),
  ]);

  const metrics: AuraMetricItem[] = [];
  const blocks: AuraBlock[] = [];
  let rateNum: number | null = null;

  if (attRes.status === "fulfilled" && attRes.value?.stats) {
    const s = attRes.value.stats;
    if (s.rate !== undefined && s.rate !== null) {
      rateNum = Number(s.rate);
      metrics.push({
        label: "出勤率",
        value: `${s.rate}%`,
        tone: rateNum >= 90 ? "positive" : rateNum >= 80 ? "warning" : "danger",
      });
    }
    if (s.present !== undefined) {
      metrics.push({ label: "出勤", value: `${s.present} 节`, tone: "positive" });
    }
    if (s.absent !== undefined) {
      const a = Number(s.absent);
      metrics.push({
        label: "缺勤",
        value: `${a} 节`,
        tone: a === 0 ? "positive" : a <= 3 ? "warning" : "danger",
      });
    }
    if (s.late !== undefined && Number(s.late) > 0) {
      metrics.push({ label: "迟到", value: `${s.late} 节`, tone: "warning" });
    }
  }

  if (metrics.length > 0) {
    blocks.push({ type: "metrics", items: metrics });
  }

  if (rateNum !== null && !Number.isNaN(rateNum)) {
    blocks.push({
      type: "progress",
      title: "出勤达标进度",
      items: [
        {
          label: "本周期出勤率",
          detail: `${rateNum.toFixed(0)}% / 达标线 80%`,
          ratio: Math.max(0, Math.min(1, rateNum / 100)),
          tone: rateNum >= 90 ? "positive" : rateNum >= 80 ? "accent" : "danger",
        },
      ],
    });
    if (rateNum < 80) {
      blocks.push({
        type: "notice",
        title: "考勤预警",
        body: `当前出勤率 ${rateNum.toFixed(0)}% 低于 80% 达标线，请关注缺勤情况。`,
        tone: "warning",
      });
    }
  }

  if (reportRes.status === "fulfilled" && reportRes.value) {
    const scores = extractReportSummary(reportRes.value);
    if (scores.length > 0) {
      blocks.push({ type: "key_values", title: "成绩与课程等级", items: scores.slice(0, 12) });
    }
  }

  if (attRes.status === "fulfilled" && Array.isArray(attRes.value?.days) && attRes.value.days.length > 0) {
    const recentDays = attRes.value.days.slice(-7).reverse();
    blocks.push({
      type: "timeline",
      title: "近期考勤记录",
      events: recentDays.map((d: any) => {
        const p = Number(d.present ?? d.present_count ?? 0);
        const a = Number(d.absent ?? d.absent_count ?? 0);
        const l = Number(d.late ?? d.late_count ?? 0);
        return {
          date: sanitizeText(d.date || d.class_date || "-"),
          title: `出勤 ${p} · 缺勤 ${a}${l > 0 ? ` · 迟到 ${l}` : ""}`,
          detail: a === 0 && l === 0 ? "全勤" : undefined,
          tone: a > 0 ? "danger" : l > 0 ? "warning" : "positive",
        };
      }),
    });
  }

  return {
    action_id: "student_overview",
    title: "实时学业总览",
    subtitle: "经 Cloudflare 边缘匿名转发（缓存 10 分钟）",
    cache_ttl_sec: 600,
    blocks,
  };
}

async function fetchStudentExams(studentId: string, upstream: UpstreamClient): Promise<AuraActionData> {
  const data = await upstream.fetchJson<any>(`/get_student_report_data.php?student_id=${encodeURIComponent(studentId)}`);
  const blocks: AuraBlock[] = [];
  const report = data.report || {};

  const metrics: AuraMetricItem[] = [];
  const level = sanitizeText(report.current_level || report.esl_level || report.level || data.student?.level_label);
  if (level) metrics.push({ label: "当前等级", value: level, tone: "accent" });
  const entLevel = sanitizeText(report.entrance_level || report.entrance_score);
  if (entLevel) metrics.push({ label: "入学评级", value: entLevel, tone: "neutral" });
  if (metrics.length > 0) blocks.push({ type: "metrics", items: metrics });

  const keyScores = extractReportSummary(data);
  if (keyScores.length > 0) {
    blocks.push({ type: "key_values", title: "入学测试与阶段评定", items: keyScores });
  }

  const groups: Array<[string, any]> = [
    ["周测成绩 (Weekly)", data.weekly_scores],
    ["月测成绩 (Monthly)", data.monthly_scores],
    ["模考成绩", data.toeic_mocks],
  ];
  for (const [title, arr] of groups) {
    if (Array.isArray(arr) && arr.length > 0) {
      blocks.push({
        type: "table",
        title,
        columns: ["周次/日期", "听力", "阅读", "总分"],
        rows: arr.slice(0, 12).map((item: any, idx: number) => [
          sanitizeText(item.week || item.exam_date || item.month || `#${idx + 1}`),
          sanitizeText(item.listening ?? item.listening_score ?? item.L ?? "-"),
          sanitizeText(item.reading ?? item.reading_score ?? item.R ?? "-"),
          sanitizeText(item.total ?? item.total_score ?? item.score ?? item.overall ?? "-"),
        ]),
      });
    }
  }

  if (blocks.length === 0) {
    blocks.push({ type: "notice", title: "暂无成绩", body: "该学生暂未录入阶段考试或课程成绩记录。", tone: "info" });
  }

  return {
    action_id: "student_exams",
    title: "考试成绩与课程评分",
    subtitle: "经 Cloudflare 边缘匿名转发（缓存 15 分钟）",
    cache_ttl_sec: 900,
    blocks,
  };
}

async function fetchStudentAttendance(
  studentId: string,
  studentNo: string,
  upstream: UpstreamClient
): Promise<AuraActionData> {
  const [reportRes, byDateRes] = await Promise.allSettled([
    upstream.fetchJson<any>(
      `/ajax/attendance_list_student_report.php?student_id=${encodeURIComponent(studentId)}&student_no=${encodeURIComponent(studentNo)}`
    ),
    upstream.fetchJson<any>(
      `/attendance_dashboard_student_ajax.php?action=student_attendance_by_date&student_id=${encodeURIComponent(studentId)}`
    ),
  ]);

  const blocks: AuraBlock[] = [];
  const metrics: AuraMetricItem[] = [];

  if (reportRes.status === "fulfilled" && reportRes.value?.stats) {
    const s = reportRes.value.stats;
    if (s.rate !== undefined) {
      const rn = Number(s.rate);
      metrics.push({ label: "出勤率", value: `${s.rate}%`, tone: rn >= 90 ? "positive" : rn >= 80 ? "warning" : "danger" });
    }
    if (s.present !== undefined) metrics.push({ label: "出勤", value: `${s.present}`, tone: "positive" });
    if (s.absent !== undefined) metrics.push({ label: "缺勤", value: `${s.absent}`, tone: Number(s.absent) > 0 ? "danger" : "positive" });
    if (s.late !== undefined) metrics.push({ label: "迟到", value: `${s.late}`, tone: Number(s.late) > 0 ? "warning" : "neutral" });
  }
  if (metrics.length > 0) blocks.push({ type: "metrics", items: metrics });

  if (byDateRes.status === "fulfilled" && Array.isArray(byDateRes.value?.dates) && byDateRes.value.dates.length > 0) {
    blocks.push({
      type: "timeline",
      title: "近期每日考勤",
      events: byDateRes.value.dates.slice(0, 15).map((d: any) => {
        const p = Number(d.present_count ?? d.present ?? 0);
        const a = Number(d.absent_count ?? d.absent ?? 0);
        const l = Number(d.late_count ?? d.late ?? 0);
        const lv = Number(d.leave_count ?? d.leave ?? 0);
        return {
          date: sanitizeText(d.class_date || d.date || "-"),
          title: `出勤 ${p} · 缺勤 ${a}${l > 0 ? ` · 迟到 ${l}` : ""}${lv > 0 ? ` · 请假 ${lv}` : ""}`,
          detail: a === 0 && l === 0 ? "全勤" : undefined,
          tone: a > 0 ? "danger" : l > 0 ? "warning" : "positive",
        };
      }),
    });
  }

  if (blocks.length === 0) {
    blocks.push({ type: "notice", title: "暂无考勤", body: "暂无该学生的近期考勤记录。", tone: "info" });
  }

  return {
    action_id: "student_attendance",
    title: "考勤记录",
    subtitle: "经 Cloudflare 边缘匿名转发（缓存 10 分钟）",
    cache_ttl_sec: 600,
    blocks,
  };
}

async function fetchStudentSchedule(
  studentId: string,
  studentNo: string,
  upstream: UpstreamClient
): Promise<AuraActionData> {
  // Uses reliable read-only endpoints: get_student_detail.php + latest attendance day period list
  const [detailRes, attRes] = await Promise.allSettled([
    upstream.fetchJson<any>(`/get_student_detail.php?action=get&student_id=${encodeURIComponent(studentId)}`),
    upstream.fetchJson<any>(
      `/ajax/attendance_list_student_report.php?student_id=${encodeURIComponent(studentId)}&student_no=${encodeURIComponent(studentNo)}`
    ),
  ]);

  const blocks: AuraBlock[] = [];
  if (detailRes.status === "fulfilled" && detailRes.value?.student) {
    const st = detailRes.value.student;
    const kv = [
      ["课程", st.course_name || st.course],
      ["排课等级", st.schedule_level],
      ["入学等级", st.entrance_level],
      ["ESL 等级", st.esl_level],
      ["教务顾问 (AA)", st.aa_name],
      ["一对一课时", st.one_to_one],
      ["团体课时", st.group_class],
      ["选修课时", st.elective_class],
    ]
      .map(([l, v]) => ({ label: String(l), value: sanitizeText(v) }))
      .filter((i) => i.value.length > 0);
    if (kv.length > 0) {
      blocks.push({ type: "key_values", title: "课程配置与等级", items: kv });
    }
    const segs = st.course_schedule || st.course_schedule_segments;
    if (Array.isArray(segs) && segs.length > 0) {
      blocks.push({
        type: "table",
        title: "阶段课程规划",
        columns: ["课程", "开始日期", "结束日期", "状态"],
        rows: segs.slice(0, 10).map((s: any) => [
          sanitizeText(s.course_name || s.course_code || "-"),
          sanitizeText(s.start_date || "-"),
          sanitizeText(s.end_date || "-"),
          sanitizeText(s.status || "-"),
        ]),
      });
    }
  }

  if (attRes.status === "fulfilled" && Array.isArray(attRes.value?.days) && attRes.value.days.length > 0) {
    const latestDay = attRes.value.days[attRes.value.days.length - 1];
    const periods = latestDay?.periods || latestDay?.classes || latestDay?.records;
    if (Array.isArray(periods) && periods.length > 0) {
      blocks.push({
        type: "table",
        title: `最近排课明细 (${sanitizeText(latestDay.date || latestDay.class_date)})`,
        columns: ["节次", "科目 / 教室", "教师", "状态"],
        rows: periods.slice(0, 12).map((p: any) => [
          sanitizeText(p.period || p.class_no || "-"),
          [sanitizeText(p.subject || p.section_name), sanitizeText(p.room_name || p.classroom)].filter(Boolean).join(" · ") || "-",
          sanitizeText(p.teacher_name || "-"),
          sanitizeText(p.status || "-"),
        ]),
      });
    }
  }

  if (blocks.length === 0) {
    blocks.push({ type: "notice", title: "课程表", body: "暂未查询到当前激活的排课明细。", tone: "info" });
  }

  return {
    action_id: "student_schedule",
    title: "课程表与排课配置",
    subtitle: "经 Cloudflare 边缘匿名转发（缓存 15 分钟）",
    cache_ttl_sec: 900,
    blocks,
  };
}

async function fetchTeacherDetail(teacherId: string, upstream: UpstreamClient): Promise<AuraActionData> {
  const data = await upstream.fetchJson<any>(`/get_teacher_detail.php?teacher_id=${encodeURIComponent(teacherId)}`);
  const teacher = data.teacher || {};
  const students: any[] = Array.isArray(data.students) ? data.students : [];

  const blocks: AuraBlock[] = [
    {
      type: "metrics",
      items: [
        { label: "当前带教学生", value: `${students.length} 人`, tone: "accent" },
        { label: "在职状态", value: sanitizeText(teacher.status || "ACTIVE"), tone: "positive" },
      ],
    },
  ];

  const items = [
    ["全名", teacher.teacher_name],
    ["简称", teacher.name],
    ["负责课程", teacher.course_assigned],
    ["教授科目", teacher.teaching_subjects],
    ["教学专长", teacher.teaching_skills],
  ]
    .map(([label, v]) => ({ label: String(label), value: sanitizeText(v) }))
    .filter((i) => i.value.length > 0);

  if (items.length > 0) blocks.push({ type: "key_values", title: "教师实时信息", items });

  if (students.length > 0) {
    blocks.push({
      type: "table",
      title: "当前授课学生",
      columns: ["学号", "学生姓名", "国籍", "类型"],
      rows: students.slice(0, 25).map((s) => [
        sanitizeText(s.student_no || s.student_id || "-"),
        sanitizeText(s.passport_name || s.name || "-"),
        sanitizeText(s.nationality || "-"),
        sanitizeText(s.student_type || "regular"),
      ]),
    });
  }

  return {
    action_id: "teacher_detail",
    title: "教师在教学生与详情",
    subtitle: "经 Cloudflare 边缘匿名转发（缓存 15 分钟）",
    cache_ttl_sec: 900,
    blocks,
  };
}

function extractReportSummary(data: any): Array<{ label: string; value: string }> {
  const out: Array<{ label: string; value: string }> = [];
  const report = data.report || {};
  const period = data.course_report_period || {};
  const diploma = data.diploma_certificate || {};

  const push = (label: string, val: unknown) => {
    const s = sanitizeText(val);
    if (s) out.push({ label, value: s });
  };

  push("当前课程", data.student?.course_name || report.course_name);
  push("报告周期", [sanitizeText(period.start_date), sanitizeText(period.end_date)].filter(Boolean).join(" ~ "));
  push("入学等级", report.entrance_level || report.entrance_score);
  push("当前等级", report.current_level || report.esl_level || report.level);
  push("听力 (L)", report.listening ?? report.entrance_listening ?? report.listening_score);
  push("阅读 (R)", report.reading ?? report.entrance_reading ?? report.reading_score);
  push("写作 (W)", report.writing ?? report.entrance_writing ?? report.writing_score);
  push("口语 (S)", report.speaking ?? report.entrance_speaking ?? report.speaking_score);
  push("综合总分", report.total ?? report.overall ?? report.total_score);
  push("结业证书状态", diploma.status || diploma.eligible);
  return out;
}
