import type { ActionBlock, ActionMetric, ActionRequestPayload, ActionResponsePayload } from "./types";
import { UpstreamClient } from "./upstream";

function clean(v: unknown): string {
  if (v === null || v === undefined) return "";
  const s = String(v).trim();
  return s.toLowerCase() === "null" ? "" : s;
}

function nowIso(): string {
  return new Date().toISOString();
}

export async function handleActionRequest(
  pathname: string,
  req: ActionRequestPayload,
  upstream: UpstreamClient
): Promise<ActionResponsePayload> {
  const rawId = clean(req.raw_id || req.entity_id.replace(/^(stu:|tch:)/, ""));
  if (!rawId) {
    return errorResp(req.action_id, "缺少实体 ID");
  }

  switch (pathname) {
    case "/v1/action/student/overview":
      return studentOverview(req.action_id, rawId, req.fields || {}, upstream);
    case "/v1/action/student/exams":
      return studentExams(req.action_id, rawId, upstream);
    case "/v1/action/student/attendance":
      return studentAttendance(req.action_id, rawId, req.fields || {}, upstream);
    case "/v1/action/student/schedule":
      return studentSchedule(req.action_id, rawId, upstream);
    case "/v1/action/teacher/detail":
      return teacherDetail(req.action_id, rawId, upstream);
    default:
      return errorResp(req.action_id, `未知 Action 路径: ${pathname}`);
  }
}

async function studentOverview(
  actionId: string,
  studentId: string,
  fields: Record<string, string>,
  upstream: UpstreamClient
): Promise<ActionResponsePayload> {
  const studentNo = clean(fields["student_no"]);
  const [schedRes, attRes, reportRes] = await Promise.allSettled([
    upstream.fetchJson<any>(`/ajax/get_student_schedule_info.php?student_id=${encodeURIComponent(studentId)}`),
    upstream.fetchJson<any>(
      `/ajax/attendance_list_student_report.php?student_id=${encodeURIComponent(studentId)}&student_no=${encodeURIComponent(studentNo)}`
    ),
    upstream.fetchJson<any>(`/get_student_report_data.php?student_id=${encodeURIComponent(studentId)}`),
  ]);

  const metrics: ActionMetric[] = [];
  const blocks: ActionBlock[] = [];

  if (attRes.status === "fulfilled" && attRes.value) {
    const att = attRes.value;
    const summary = att.summary || att.stats || att;
    const rate = clean(summary.attendance_rate ?? summary.rate ?? summary.present_rate);
    const present = clean(summary.total_present ?? summary.present ?? summary.present_count);
    const absent = clean(summary.total_absent ?? summary.absent ?? summary.absent_count);
    if (rate) {
      metrics.push({
        label: "出勤率",
        value: rate.endsWith("%") ? rate : `${rate}%`,
        tone: parseFloat(rate) >= 90 ? "positive" : parseFloat(rate) >= 75 ? "warning" : "danger",
      });
    } else if (present) {
      metrics.push({ label: "已出勤", value: `${present} 节`, tone: "positive" });
    }
    if (absent) {
      metrics.push({
        label: "缺勤",
        value: `${absent} 节`,
        tone: Number(absent) === 0 ? "positive" : Number(absent) <= 3 ? "warning" : "danger",
      });
    }
  }

  if (schedRes.status === "fulfilled" && schedRes.value?.enrollments) {
    const enrolls: any[] = Array.isArray(schedRes.value.enrollments) ? schedRes.value.enrollments : [];
    metrics.push({ label: "在修节次", value: `${enrolls.length} 节/天`, tone: "accent" });
    if (enrolls.length > 0) {
      blocks.push({
        type: "table",
        title: "当前课程表",
        columns: ["节次", "时间", "教室 / 课程", "教师"],
        rows: enrolls.slice(0, 12).map((e) => [
          clean(e.class_no || e.period || "-"),
          [clean(e.start_time).slice(0, 5), clean(e.end_time).slice(0, 5)].filter(Boolean).join("-") || "-",
          [clean(e.room_name), clean(e.section_name)].filter(Boolean).join(" · ") || "-",
          clean(e.teacher_name || "-"),
        ]),
      });
    }
  }

  if (reportRes.status === "fulfilled" && reportRes.value) {
    const rep = reportRes.value;
    const examItems = extractKeyScores(rep);
    if (examItems.length > 0) {
      blocks.push({
        type: "key_values",
        title: "最新成绩与等级摘要",
        items: examItems.slice(0, 10),
      });
    }
  }

  return {
    format: "action-response/1",
    ok: true,
    action_id: actionId,
    title: "实时学业总览",
    subtitle: "已通过边缘节点实时拉取",
    fetched_at: nowIso(),
    metrics,
    blocks,
  };
}

async function studentExams(
  actionId: string,
  studentId: string,
  upstream: UpstreamClient
): Promise<ActionResponsePayload> {
  const data = await upstream.fetchJson<any>(
    `/get_student_report_data.php?student_id=${encodeURIComponent(studentId)}`
  );

  const metrics: ActionMetric[] = [];
  const blocks: ActionBlock[] = [];

  const level = clean(data.current_level || data.esl_level || data.student?.level_label || data.level_label);
  if (level) metrics.push({ label: "当前等级", value: level, tone: "accent" });

  const keyScores = extractKeyScores(data);
  if (keyScores.length > 0) {
    blocks.push({
      type: "key_values",
      title: "入学测试与阶段成绩",
      items: keyScores,
    });
  }

  // Weekly / monthly / mock exam arrays if present
  const scoreArrays: Array<[string, any]> = [
    ["周测成绩 (Weekly)", data.weekly_scores || data.weeklyScores],
    ["月测成绩 (Monthly)", data.monthly_scores || data.monthlyScores],
    ["TOEIC 模考", data.toeic_mocks || data.toeicMocks],
  ];
  for (const [title, arr] of scoreArrays) {
    if (Array.isArray(arr) && arr.length > 0) {
      const rows = arr.slice(0, 12).map((item: any, idx: number) => [
        clean(item.week || item.exam_date || item.month || `#${idx + 1}`),
        clean(item.listening ?? item.listening_score ?? item.L ?? "-"),
        clean(item.reading ?? item.reading_score ?? item.R ?? "-"),
        clean(item.total ?? item.total_score ?? item.score ?? item.overall ?? "-"),
      ]);
      blocks.push({
        type: "table",
        title,
        columns: ["日期/周次", "听力", "阅读", "总分"],
        rows,
      });
    }
  }

  if (blocks.length === 0) {
    blocks.push({
      type: "key_values",
      title: "考试成绩",
      items: [{ label: "状态", value: "暂无已录入的考试成绩记录" }],
    });
  }

  return {
    format: "action-response/1",
    ok: true,
    action_id: actionId,
    title: "考试成绩与课程评分",
    subtitle: "实时数据",
    fetched_at: nowIso(),
    metrics,
    blocks,
  };
}

async function studentAttendance(
  actionId: string,
  studentId: string,
  fields: Record<string, string>,
  upstream: UpstreamClient
): Promise<ActionResponsePayload> {
  const studentNo = clean(fields["student_no"]);
  const [reportRes, byDateRes] = await Promise.allSettled([
    upstream.fetchJson<any>(
      `/ajax/attendance_list_student_report.php?student_id=${encodeURIComponent(studentId)}&student_no=${encodeURIComponent(studentNo)}`
    ),
    upstream.fetchJson<any>(
      `/attendance_dashboard_student_ajax.php?action=student_attendance_by_date&student_id=${encodeURIComponent(studentId)}`
    ),
  ]);

  const metrics: ActionMetric[] = [];
  const blocks: ActionBlock[] = [];

  if (reportRes.status === "fulfilled" && reportRes.value) {
    const r = reportRes.value;
    const sum = r.summary || r.stats || r;
    const pairs: Array<[string, unknown, ActionMetric["tone"]]> = [
      ["出勤率", sum.attendance_rate ?? sum.rate ?? sum.present_rate, "positive"],
      ["出勤", sum.total_present ?? sum.present ?? sum.present_count, "positive"],
      ["缺勤", sum.total_absent ?? sum.absent ?? sum.absent_count, "danger"],
      ["迟到", sum.total_late ?? sum.late ?? sum.late_count, "warning"],
    ];
    for (const [label, val, tone] of pairs) {
      const s = clean(val);
      if (s) metrics.push({ label, value: s, tone });
    }
  }

  if (byDateRes.status === "fulfilled" && byDateRes.value) {
    const list = byDateRes.value.dates || byDateRes.value.records || byDateRes.value.data || [];
    if (Array.isArray(list) && list.length > 0) {
      blocks.push({
        type: "timeline",
        title: "近期每日考勤",
        events: list.slice(0, 15).map((d: any) => {
          const p = Number(d.present ?? d.P ?? 0);
          const a = Number(d.absent ?? d.A ?? 0);
          const l = Number(d.late ?? d.L ?? 0);
          const lv = Number(d.leave ?? d.excused ?? 0);
          const tone = a > 0 ? "danger" : l > 0 ? "warning" : "positive";
          return {
            date: clean(d.class_date || d.date || "-"),
            title: `出勤 ${p} · 缺勤 ${a}${l > 0 ? ` · 迟到 ${l}` : ""}${lv > 0 ? ` · 请假 ${lv}` : ""}`,
            detail: a === 0 && l === 0 ? "全勤" : undefined,
            tone,
          };
        }),
      });
    }
  }

  if (blocks.length === 0 && metrics.length === 0) {
    blocks.push({
      type: "key_values",
      title: "考勤记录",
      items: [{ label: "状态", value: "暂无近期考勤数据" }],
    });
  }

  return {
    format: "action-response/1",
    ok: true,
    action_id: actionId,
    title: "考勤记录",
    subtitle: "实时数据",
    fetched_at: nowIso(),
    metrics,
    blocks,
  };
}

async function studentSchedule(
  actionId: string,
  studentId: string,
  upstream: UpstreamClient
): Promise<ActionResponsePayload> {
  const data = await upstream.fetchJson<any>(
    `/ajax/get_student_schedule_info.php?student_id=${encodeURIComponent(studentId)}`
  );
  const enrolls: any[] = Array.isArray(data.enrollments) ? data.enrollments : [];
  const books: any[] = Array.isArray(data.textbooks) ? data.textbooks : [];

  const metrics: ActionMetric[] = [
    { label: "每日课时", value: `${enrolls.length} 节`, tone: "accent" },
    { label: "使用教材", value: `${books.length} 本`, tone: "neutral" },
  ];

  const blocks: ActionBlock[] = [];
  if (enrolls.length > 0) {
    blocks.push({
      type: "table",
      title: "每日课程表",
      columns: ["节次", "时间", "教室 / 科目", "任课教师"],
      rows: enrolls.map((e) => [
        clean(e.class_no || e.period || "-"),
        [clean(e.start_time).slice(0, 5), clean(e.end_time).slice(0, 5)].filter(Boolean).join("-") || "-",
        [clean(e.room_name), clean(e.section_name)].filter(Boolean).join(" · ") || "-",
        clean(e.teacher_name || "-"),
      ]),
    });
  }
  if (books.length > 0) {
    blocks.push({
      type: "key_values",
      title: "当前教材",
      items: books.map((b) => ({
        label: clean(b.textbook_code || "教材"),
        value: clean(b.textbook_name || "-"),
      })),
    });
  }

  return {
    format: "action-response/1",
    ok: true,
    action_id: actionId,
    title: "课程表与教材",
    subtitle: "实时数据",
    fetched_at: nowIso(),
    metrics,
    blocks,
  };
}

async function teacherDetail(
  actionId: string,
  teacherId: string,
  upstream: UpstreamClient
): Promise<ActionResponsePayload> {
  const data = await upstream.fetchJson<any>(
    `/get_teacher_detail.php?teacher_id=${encodeURIComponent(teacherId)}`
  );
  const teacher = data.teacher || {};
  const students: any[] = Array.isArray(data.students) ? data.students : [];

  const metrics: ActionMetric[] = [
    { label: "当前带教学生", value: `${students.length} 人`, tone: "accent" },
    { label: "状态", value: clean(teacher.status || "ACTIVE"), tone: "positive" },
  ];

  const blocks: ActionBlock[] = [];
  const infoItems = [
    ["姓名", teacher.teacher_name || teacher.name],
    ["简称", teacher.name],
    ["分配课程", teacher.course_assigned],
    ["教授科目", teacher.teaching_subjects],
    ["教学技能", teacher.teaching_skills],
    ["邮箱", teacher.email],
    ["电话", teacher.phone],
  ]
    .map(([label, v]) => ({ label: String(label), value: clean(v) }))
    .filter((i) => i.value.length > 0);

  if (infoItems.length > 0) {
    blocks.push({ type: "key_values", title: "教师实时信息", items: infoItems });
  }

  if (students.length > 0) {
    blocks.push({
      type: "table",
      title: "当前授课学生",
      columns: ["学号", "学生姓名", "国籍", "类型"],
      rows: students.slice(0, 25).map((s) => [
        clean(s.student_no || s.student_id || "-"),
        clean(s.passport_name || s.name || "-"),
        clean(s.nationality || "-"),
        clean(s.student_type || "regular"),
      ]),
    });
  }

  return {
    format: "action-response/1",
    ok: true,
    action_id: actionId,
    title: "教师在教学生与详情",
    subtitle: "实时数据",
    fetched_at: nowIso(),
    metrics,
    blocks,
  };
}

function extractKeyScores(data: any): Array<{ label: string; value: string }> {
  const out: Array<{ label: string; value: string }> = [];
  const push = (label: string, val: unknown) => {
    const s = clean(val);
    if (s) out.push({ label, value: s });
  };
  const ent = data.entrance_exam || data.entranceExam || data.entrance;
  if (ent && typeof ent === "object") {
    push("入学考试总分", ent.total ?? ent.overall ?? ent.score ?? ent.level);
    push("入学听力 (L)", ent.listening ?? ent.L);
    push("入学阅读 (R)", ent.reading ?? ent.R);
    push("入学写作 (W)", ent.writing ?? ent.W);
    push("入学口语 (S)", ent.speaking ?? ent.S);
  }
  const evalObj = data.evaluation || data.latest_evaluation;
  if (evalObj && typeof evalObj === "object") {
    push("综合评定", evalObj.overall ?? evalObj.score ?? evalObj.grade);
  }
  push("ESL 等级", data.esl_level ?? data.student?.esl_level);
  push("当前课程", data.course_name ?? data.student?.course_name);
  return out;
}

function errorResp(actionId: string, msg: string): ActionResponsePayload {
  return {
    format: "action-response/1",
    ok: false,
    action_id: actionId,
    title: "查询失败",
    fetched_at: nowIso(),
    metrics: [],
    blocks: [],
    error: msg,
  };
}
