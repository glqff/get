"""离线联调用的「替身模型」。

它不是模型：只按提示词的类型回放固定格式的输出（意图 / 查询计划 / 话术 / 记忆 / 评测），
用来在模型网关不可用时验证平台链路——SQL 仍然真实地下发到数据源，图表、表格、CSV、收藏、评测都是真数据。
它只认识下面几类问题（针对 ecom_dw 示例库）：工单量 / 退款单量指标、工单明细、退款 Top 卖家 + 商家信息（跨表）、退款分析。
审核 Agent 的结论由「审核要点」里的测试标记决定，见 review()。

用法（与平台同一个 Docker 网络）：
  docker run -d --name get-mock-llm --network get_default -v "$PWD/scripts/dev:/mock:ro" get-executor:local \
      python -m uvicorn mock_llm:app --app-dir /mock --host 0.0.0.0 --port 9999
然后在「空间配置 → 模型」里添加供应商：地址 http://get-mock-llm:9999，模型 mock-bi，
协议选 anthropic（走 /v1/messages，流式）或 openai-completions（走 /v1/chat/completions）都可以。
"""
import asyncio
import datetime as dt
import json
import os
import re

from fastapi import FastAPI, Request
from fastapi.responses import StreamingResponse

app = FastAPI(title="GET mock LLM")
CHUNK_DELAY = float(os.getenv("MOCK_CHUNK_DELAY", "0.03"))  # 流式输出每一小段之间的间隔（秒）
TICKET = "ecom_dw.dwm_cs_ticket_detail_di"
REFUND = "ecom_dw.dwm_trade_refund_detail_di"
MERCHANT = "ecom_dw.dim_merchant_df"


def _after(text: str, tag: str) -> str:
    m = re.search(re.escape(tag) + r"\s*(.*)", text)
    return m.group(1).strip() if m else ""


def _question(user: str) -> str:
    m = re.search(r"【用户问题】\s*(.+?)(?:\n【|\Z)", user, re.S)
    if m:
        return m.group(1).strip()
    return _after(user, "【问题】")


def _scenario(q: str) -> str:
    if "商家类型" in q or "保证金" in q:
        return "cross"
    if any(k in q for k in ("列出", "明细", "导出", "清单")):
        return "detail"
    if any(k in q for k in ("分析", "为什么", "原因")):
        return "analysis"
    return "metric_refund" if "退" in q else "metric_ticket"


def _days(q: str, default: int = 7) -> int:
    m = re.search(r"最近\s*(\d+)\s*天", q)
    if m:
        return max(1, int(m.group(1)))
    if "两周" in q:
        return 14
    if "30天" in q or "一个月" in q:
        return 30
    return default


def intent(user: str) -> dict:
    q = _question(user)
    if any(k in q for k in ("你好", "你是谁", "能做什么")):
        return {"intent": "chat", "rewritten": q, "metric_codes": [], "metric_names": [], "need_new_metric": False, "tables": [],
                "time_range": None, "dimensions": [], "filters": [], "top_n": None, "chart_pref": None, "clarify": None,
                "reply": "我是 GET 智能问数助手（当前由离线替身模型应答），可以查指标、看明细、做分析。",
                "suggestions": ["最近7天的工单量是多少？", "列出最近7天的工单明细", "分析一下最近两周退款单量的变化原因"]}
    sc = _scenario(q)
    today = dt.date.fromisoformat(re.search(r"今天：(\d{4}-\d{2}-\d{2})", user).group(1))
    n = _days(q, 14 if sc == "analysis" else 3 if sc == "detail" and "最近" not in q else 7)
    start = today - dt.timedelta(days=n - 1)
    name = {"metric_ticket": "工单量", "metric_refund": "退款单量", "analysis": "退款单量"}.get(sc)
    codes = []
    if name:
        m = re.search(r"- (m_[a-z0-9_]+)｜" + name, user)
        if m:
            codes = [m.group(1)]
    tables = {"metric_ticket": [TICKET], "detail": [TICKET], "metric_refund": [REFUND], "analysis": [REFUND], "cross": [REFUND, MERCHANT]}[sc]
    filters = [{"field": "priority_name", "op": "=", "value": "加急"}] if sc == "detail" and "加急" in q else []
    pref = next((v for k, v in (("帕累托", "pareto"), ("饼图", "pie"), ("柱状", "bar"), ("折线", "line")) if k in q), None)
    return {"intent": {"metric_ticket": "metric", "metric_refund": "metric", "detail": "detail", "cross": "detail", "analysis": "analysis"}[sc],
            "rewritten": f"{q.rstrip('？?。')}（{start} 至 {today}）", "metric_codes": codes, "metric_names": [name] if name else [],
            "need_new_metric": bool(name) and not codes, "tables": tables,
            "time_range": {"label": f"最近{n}天", "start": start.isoformat(), "end": today.isoformat(), "grain": "day"},
            "dimensions": [], "filters": filters, "top_n": 10 if sc == "cross" else None, "chart_pref": pref,
            "clarify": None, "reply": None, "suggestions": []}


def _metric(name: str, code, table: str, key: str, alias: str, domain: str, dims: list[str]) -> dict:
    return {"code": code, "name": name, "unit": "单", "metric_type": "atomic",
            "caliber": f"统计周期内（按业务日期 pt）的{name[:-1]}数量，按 {key} 去重计数，不限定状态",
            "caliber_sql": f"SELECT COUNT(DISTINCT {key}) AS {alias} FROM {table} WHERE {{time_filter}}",
            "dimensions": dims, "source_tables": [table], "domain": domain, "period": "day", "time_column": "pt", "is_new": code is None}


def plan(user: str) -> dict:
    q = _after(user, "【问题】")
    sc = _scenario(q)
    if "【意图】detail" in user and sc not in ("detail", "cross"):
        sc = "detail"
    m = re.search(r"【时间范围】(\d{4}-\d{2}-\d{2}) ~ (\d{4}-\d{2}-\d{2}).*?上一个等长周期：(\d{4}-\d{2}-\d{2}) ~ (\d{4}-\d{2}-\d{2})", user)
    s, e, ps, pe = m.groups() if m else ("2026-11-24", "2026-11-30", "2026-11-17", "2026-11-23")
    rng = f"pt BETWEEN '{s}' AND '{e}'"
    code = None
    cm = re.search(r"- 编码 (m_[a-z0-9_]+)｜", user)
    if cm:
        code = cm.group(1)
    try:
        user_filters = json.loads(_after(user, "【用户筛选】") or "[]")
    except Exception:
        user_filters = []
    base = {"metrics": [], "additive": True, "steps": [], "combine": None, "detail_columns": [], "applied_filters": [], "notes": []}

    if sc in ("metric_ticket", "metric_refund"):
        if sc == "metric_ticket":
            t, key, alias, name, dim, dim_cn = TICKET, "ticket_id", "ticket_cnt", "工单量", "level1_type_name", "工单一级类型"
            base["metrics"] = [_metric(name, code, t, key, alias, "客服域", ["level1_type_name", "priority_name", "ticket_status_name", "level1_category_name"])]
        else:
            t, key, alias, name, dim, dim_cn = REFUND, "refund_id", "refund_cnt", "退款单量", "refund_reason", "退款原因"
            base["metrics"] = [_metric(name, code, t, key, alias, "交易域", ["refund_reason", "level1_category_name", "refund_type_name", "refund_status_name"])]
        agg = f"COUNT(DISTINCT {key}) AS {alias}"
        base["steps"] = [
            {"id": "s1", "purpose": "trend", "title": f"每日{name}", "sql": f"SELECT pt AS dt, {agg} FROM {t} WHERE {rng} GROUP BY pt ORDER BY pt",
             "explain": f"取 {s} 到 {e} 的记录，按业务日期分组，统计每天去重后的数量。", "x": "dt", "y": [alias], "y_labels": [name], "x_label": "日期", "unit": "单"},
            {"id": "s2", "purpose": "breakdown", "title": f"{name}按{dim_cn}分布",
             "sql": f"SELECT COALESCE(NULLIF({dim}, ''), '未填写') AS {dim}, {agg} FROM {t} WHERE {rng} GROUP BY COALESCE(NULLIF({dim}, ''), '未填写') ORDER BY {alias} DESC LIMIT 20",
             "explain": f"同一时间范围内按{dim_cn}分组统计，按数量从高到低取前 20 个。", "x": dim, "y": [alias], "y_labels": [name], "x_label": dim_cn, "unit": "单"},
            {"id": "s3", "purpose": "total", "title": f"{name}合计", "sql": f"SELECT {agg} FROM {t} WHERE {rng}", "explain": "整个时间范围的合计。", "x": None, "y": [alias], "y_labels": [name], "unit": "单"},
            {"id": "s4", "purpose": "compare", "title": f"上一周期{name}", "sql": f"SELECT {agg} FROM {t} WHERE pt BETWEEN '{ps}' AND '{pe}'",
             "explain": f"上一个等长周期（{ps} 到 {pe}）的合计，用来算环比。", "x": None, "y": [alias], "y_labels": [name], "unit": "单"}]
        base["notes"] = [f"{name}按业务日期 pt 统计，按 {key} 去重；没有限定状态。"]
        return base

    if sc == "analysis":
        base["metrics"] = [_metric("退款单量", code, REFUND, "refund_id", "refund_cnt", "交易域", ["refund_reason", "level1_category_name"])]
        both = f"pt BETWEEN '{ps}' AND '{e}'"
        cur = f"COUNT(DISTINCT CASE WHEN {rng} THEN refund_id END)"
        prev = f"COUNT(DISTINCT CASE WHEN pt BETWEEN '{ps}' AND '{pe}' THEN refund_id END)"
        base["steps"] = [
            {"id": "s1", "purpose": "trend", "title": "每日退款单量", "sql": f"SELECT pt AS dt, COUNT(DISTINCT refund_id) AS refund_cnt FROM {REFUND} WHERE {rng} GROUP BY pt ORDER BY pt",
             "explain": "按业务日期统计每天的退款单量。", "x": "dt", "y": ["refund_cnt"], "y_labels": ["退款单量"], "x_label": "日期", "unit": "单"},
            {"id": "s2", "purpose": "compare", "title": "本周期与上一周期对比",
             "sql": f"SELECT {cur} AS cur_cnt, {prev} AS prev_cnt, {cur} - {prev} AS diff_cnt FROM {REFUND} WHERE {both}",
             "explain": "一次查出本周期与上一个等长周期的退款单量和差值。", "x": None, "y": ["cur_cnt", "prev_cnt", "diff_cnt"],
             "y_labels": ["本周期退款单量", "上周期退款单量", "变化量"], "unit": "单"},
            {"id": "s3", "purpose": "breakdown", "title": "按退款原因分布",
             "sql": f"SELECT COALESCE(NULLIF(refund_reason, ''), '未填写') AS refund_reason, COUNT(DISTINCT refund_id) AS refund_cnt FROM {REFUND} WHERE {rng} GROUP BY COALESCE(NULLIF(refund_reason, ''), '未填写') ORDER BY refund_cnt DESC LIMIT 20",
             "explain": "按退款原因分组，看哪些原因贡献最多。", "x": "refund_reason", "y": ["refund_cnt"], "y_labels": ["退款单量"], "x_label": "退款原因", "unit": "单"},
            {"id": "s4", "purpose": "breakdown", "title": "按一级类目分布",
             "sql": f"SELECT level1_category_name, COUNT(DISTINCT refund_id) AS refund_cnt FROM {REFUND} WHERE {rng} GROUP BY level1_category_name ORDER BY refund_cnt DESC LIMIT 20",
             "explain": "按一级类目分组，看哪些品类贡献最多。", "x": "level1_category_name", "y": ["refund_cnt"], "y_labels": ["退款单量"], "x_label": "一级类目", "unit": "单"}]
        base["notes"] = ["退款单量按 refund_id 去重，按业务日期 pt 统计。"]
        return base

    if sc == "cross":
        base["steps"] = [
            {"id": "s1", "purpose": "detail", "title": "退款金额最高的前 10 个卖家",
             "sql": f"SELECT seller_id, MAX(seller_name) AS seller_name, COUNT(DISTINCT refund_id) AS refund_cnt, SUM(pay_amt) AS refund_amt FROM {REFUND} WHERE {rng} AND seller_id IS NOT NULL GROUP BY seller_id ORDER BY refund_amt DESC LIMIT 10",
             "explain": "从退货明细宽表按卖家汇总退款单数与金额，取金额最高的 10 个卖家。", "x": None, "y": []},
            {"id": "s2", "purpose": "detail", "title": "这些卖家的商家类型与保证金",
             "sql": f"SELECT merchant_id, merchant_type_name, deposit_amt, deposit_freeze FROM (SELECT merchant_id, merchant_type_name, deposit_amt, deposit_freeze, ROW_NUMBER() OVER (PARTITION BY merchant_id ORDER BY pt DESC) AS rn FROM {MERCHANT} WHERE merchant_id IN ({{{{s1.seller_id}}}})) t WHERE rn = 1",
             "explain": "到商家信息表里查上一步得到的卖家，每个商家取最新的一条记录。", "x": None, "y": []}]
        base["combine"] = {"left": "s1", "right": "s2", "on": [["seller_id", "merchant_id"]], "how": "left", "purpose": "detail",
                           "title": "退款金额 Top10 卖家及商家信息", "x": None, "y": [], "y_labels": [], "x_label": ""}
        base["detail_columns"] = [{"name": "seller_id", "label": "卖家ID"}, {"name": "seller_name", "label": "卖家昵称"}, {"name": "refund_cnt", "label": "退货单数"},
                                  {"name": "refund_amt", "label": "退款金额"}, {"name": "merchant_type_name", "label": "商家类型"},
                                  {"name": "deposit_amt", "label": "保证金"}, {"name": "deposit_freeze", "label": "冻结保证金"}]
        base["applied_filters"] = [{"table": REFUND, "column": "seller_id", "op": "IS NOT NULL", "value": None, "label": "卖家ID不为空", "source": "default"}]
        base["notes"] = ["退款金额取 pay_amt 原值，字段注释没有写单位。", "商家信息表是维表，不按问题的时间范围过滤，取每个商家最新的一条。"]
        return base

    # 工单明细
    conds, applied = [rng], []
    for f in user_filters:
        col, op, val = str(f.get("field") or ""), str(f.get("op") or "=").lower(), f.get("value")
        if not re.fullmatch(r"[a-z_][a-z0-9_]*", col) or val in (None, ""):
            continue
        if op == "in" and isinstance(val, list):
            conds.append(f"{col} IN (" + ", ".join("'" + str(v).replace("'", "''") + "'" for v in val) + ")")
        elif op in ("=", "!=", ">", ">=", "<", "<=", "like"):
            conds.append(f"{col} {op.upper()} '" + str(val).replace("'", "''") + "'")
        else:
            continue
        applied.append({"table": TICKET, "column": col, "op": op, "value": val, "label": f"{col} {op} {val}", "source": "user"})
    base["steps"] = [{"id": "s1", "purpose": "detail", "title": "工单明细",
                      "sql": "SELECT ticket_id, ticket_title, level1_type_name, level2_type_name, priority_name, ticket_status_name, seller_id, seller_name, "
                             f"seller_mobile, ticket_create_time, pt FROM {TICKET} WHERE " + " AND ".join(conds) + " ORDER BY ticket_create_time DESC",
                      "explain": f"从工单明细宽表取 {s} 到 {e} 的工单" + ("，并按筛选条件过滤" if applied else "") + "，按创建时间从新到旧排列。", "x": None, "y": []}]
    base["detail_columns"] = [{"name": "ticket_id", "label": "工单编号"}, {"name": "ticket_title", "label": "工单标题"}, {"name": "level1_type_name", "label": "工单一级类型"},
                              {"name": "level2_type_name", "label": "工单二级类型"}, {"name": "priority_name", "label": "工单等级"},
                              {"name": "ticket_status_name", "label": "工单状态"}, {"name": "seller_id", "label": "卖家ID"}, {"name": "seller_name", "label": "卖家昵称"},
                              {"name": "seller_mobile", "label": "卖家手机号"}, {"name": "ticket_create_time", "label": "工单创建时间"}, {"name": "pt", "label": "业务日期"}]
    base["applied_filters"] = applied
    return base


def insight(user: str) -> str:
    rng, kpi, detail, q = _after(user, "【时间范围】"), _after(user, "【关键数字】"), _after(user, "【明细】"), _after(user, "【用户问题】")
    head = kpi if kpi and kpi != "无" else detail
    return (f"<answer>{rng}：{head}。（这段话术由离线替身模型按固定模板生成，数字来自真实查询结果。）</answer>\n"
            "<insights>\n"
            f"- **先核对口径**：本次结果的统计口径见「指标口径」或「SQL 翻译」，确认时间字段和去重方式符合你的业务定义。\n"
            f"- **关注结构**：结合分布图看是否集中在少数类型上；集中度高时优先处理排名靠前的几项。\n"
            f"- **继续下钻**：可以追问按卖家、按类目拆分，或者把时间范围放宽到最近 30 天看趋势是否持续。\n"
            "</insights>\n"
            f"<guess>{json.dumps(['把时间范围换成最近30天再看一遍', '列出最近7天的工单明细', '最近7天退款金额最高的10个卖家及其商家类型'], ensure_ascii=False)}</guess>")


def extract_metrics(user: str) -> dict:
    out = []
    for i, m in enumerate(re.finditer(r"(COUNT\s*\(\s*DISTINCT\s+(\w+)\s*\)|COUNT\s*\(\s*\*\s*\)|SUM\s*\(\s*(\w+)\s*\))\s+AS\s+(\w+)", user, re.I)):
        alias = m.group(4)
        t = re.search(r"FROM\s+([\w.]+)", user, re.I)
        table = t.group(1) if t else ""
        out.append({"name": {"ticket_cnt": "工单量", "refund_cnt": "退款单量", "order_cnt": "订单量", "pay_amt": "支付金额"}.get(alias.lower(), alias),
                    "code": "m_" + alias.lower(), "metric_type": "atomic", "unit": "元" if "amt" in alias.lower() else "单", "period": "day", "domain": "",
                    "dimensions": re.findall(r"GROUP BY\s+([\w, ]+)", user, re.I)[:1] and [x.strip() for x in re.findall(r"GROUP BY\s+([\w, ]+)", user, re.I)[0].split(",") if x.strip() != "pt"],
                    "source_tables": [table] if table else [], "time_column": "pt", "caliber": f"按 {m.group(1)} 统计",
                    "caliber_sql": f"SELECT {m.group(1)} AS {alias} FROM {table} WHERE {{time_filter}}", "synonyms": []})
        if i >= 4:
            break
    return {"metrics": out}


def review(system: str, user: str):
    """审核 Agent（SQL 审核 / 回答审核）。按「审核要点」里的测试标记决定结论，方便验证打回、重写、终止几条路径：
    - 「替身：总是打回」：每次都打回
    - 「替身：打回一次」：第一次打回，主 Agent 按意见重写后通过
    - 「替身：审核出错」：返回无法解析的内容，模拟审核 Agent 调用失败
    - 没有标记：直接通过"""
    sql = "SQL 审核 Agent" in system
    tips = _after(user, "【审核要点（空间管理员）】")
    m = re.search(r"【审核要点（空间管理员）】\n(.*?)(?:\n\n【|\Z)", user, re.S)
    tips = m.group(1) if m else tips
    again = "【你之前提过的意见】" in user
    if "替身：审核出错" in tips:
        return "这不是 JSON"
    reject = "替身：总是打回" in tips or ("替身：打回一次" in tips and not again)
    if not reject:
        return {"verdict": "pass", "summary": ("重写后的 SQL 已按意见修正，口径和范围都对得上。" if again else "SQL 的口径、时间范围和筛选条件都对得上。") if sql
                else ("重写后的回答和数据一致。" if again else "回答里的数字和结论都能在数据里找到依据。"), "issues": []}
    if sql:
        return {"verdict": "reject", "summary": "时间范围的写法需要和问题保持一致（替身模型按测试标记打回）。",
                "issues": [{"step": "s1", "problem": "时间条件没有写明起止日期", "suggestion": "按【时间范围】写出 pt 的起止日期"}]}
    return {"verdict": "reject", "summary": "回答里有一句话超出了数据（替身模型按测试标记打回）。",
            "issues": [{"step": "分析建议", "problem": "提到了没有查过的数据", "suggestion": "删掉没有数据支撑的说法"}]}


def reply(system: str, user: str):
    if "SQL 审核 Agent" in system or "回答审核 Agent" in system:
        return review(system, user)
    if "意图识别器" in system:
        return intent(user)
    if "查询规划器" in system:
        return plan(user)
    if "SQL 修复器" in system:
        m = re.search(r"【失败的 SQL】\n(.*?)\n\n【失败原因】", user, re.S)
        return {"sql": (m.group(1) if m else "SELECT 1").strip(), "explain": "替身模型不会修复 SQL，原样返回。"}
    if "根据查询结果" in system:
        return insight(user)
    if "写一份总结" in system:
        return "# 会话总结\n\n## 核心结论\n- 本次会话的问数结果见下方明细（离线替身模型按固定模板生成）。\n\n## 数据明细\n" + user[:800] + "\n\n## 建议与待确认\n- 核对各指标的统计口径。"
    if "指标治理专家" in system:
        return extract_metrics(user)
    if "负责维护「大模型记忆库」" in system:
        if "工单" in user and "加急" in user:
            return {"ops": [{"op": "add", "target_id": None, "title": "加急工单的筛选条件", "category": "term",
                             "content": "用户说「加急工单」时，对应工单明细宽表 `priority_name = '加急'`。", "tags": ["工单", "加急"], "confidence": 0.8,
                             "reason": "多轮问数里稳定出现的术语映射"}]}
        return {"ops": []}
    if "同一条知识现在有两个版本" in system:
        m = re.search(r"【人工】.*?\n(.*?)(?:\n【大模型】|\Z)", user, re.S)
        return {"title": "合并后的条目", "content": (m.group(1) if m else user)[:800], "reason": "以人工版本为准"}
    if "自迭代（RSI）" in system:
        return {"ops": [{"op": "add", "title": "工单量默认口径", "category": "caliber",
                         "content": "问「工单量」且没有其他限定时：`COUNT(DISTINCT ticket_id)`，时间用业务日期 `pt`。", "tags": ["工单"], "confidence": 0.7,
                         "reason": "评测里工单量口径不一致"}]}
    if "评测员" in system:
        dims = [("intent", "意图识别", 95), ("caliber", "指标与口径", 85), ("sql", "SQL 正确性", 85), ("data", "数据准确性", 90), ("answer", "话术与建议", 70)]
        return {"score": 85.3, "passed": True, "dimensions": [{"key": k, "name": n, "score": s, "comment": "替身模型的固定评语"} for k, n, s in dims],
                "summary": "离线替身模型给出的固定评分，仅用于验证评测链路。", "issues": [{"severity": "low", "step": "answer", "description": "话术为模板生成"}],
                "suggestions": ["接入真实模型后重新评测"], "improved_reply": ""}
    return "好"


@app.post("/v1/chat/completions")
async def chat(request: Request):
    body = await request.json()
    msgs = body.get("messages") or []
    system = "\n".join(str(m.get("content")) for m in msgs if m.get("role") == "system")
    user = "\n".join(str(m.get("content")) for m in msgs if m.get("role") == "user")
    await asyncio.sleep(1.2)  # 模拟一点延迟，方便观察界面上的进度
    out = reply(system, user)
    text = out if isinstance(out, str) else json.dumps(out, ensure_ascii=False)
    return {"id": "mock", "object": "chat.completion", "model": body.get("model") or "mock-bi",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": text}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": (len(system) + len(user)) // 2, "completion_tokens": len(text) // 2, "total_tokens": (len(system) + len(user) + len(text)) // 2}}


@app.post("/v1/messages")
async def messages(request: Request):
    """Anthropic Messages 协议（含流式），用来离线验证执行器的 Anthropic 调用路径与界面上的流式输出。"""
    body = await request.json()
    sysv = body.get("system") or ""
    system = sysv if isinstance(sysv, str) else "\n".join(str(b.get("text") or "") for b in sysv if isinstance(b, dict))

    def text_of(c):
        return c if isinstance(c, str) else "\n".join(str(b.get("text") or "") for b in c if isinstance(b, dict))

    user = "\n".join(text_of(m.get("content")) for m in body.get("messages") or [] if m.get("role") == "user")
    out = reply(system, user)
    text = out if isinstance(out, str) else json.dumps(out, ensure_ascii=False)
    usage_in, usage_out = (len(system) + len(user)) // 2, len(text) // 2
    model = body.get("model") or "mock-bi"
    if not body.get("stream"):
        await asyncio.sleep(1.0)
        return {"id": "msg_mock", "type": "message", "role": "assistant", "model": model, "content": [{"type": "text", "text": text}],
                "stop_reason": "end_turn", "stop_sequence": None, "usage": {"input_tokens": usage_in, "output_tokens": usage_out}}

    def ev(name: str, data: dict) -> str:
        return f"event: {name}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"

    async def gen():
        await asyncio.sleep(0.8)
        yield ev("message_start", {"type": "message_start", "message": {"id": "msg_mock", "type": "message", "role": "assistant", "model": model, "content": [],
                                                                        "stop_reason": None, "stop_sequence": None,
                                                                        "usage": {"input_tokens": usage_in, "output_tokens": 0}}})
        yield ev("content_block_start", {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}})
        step = 24
        for i in range(0, len(text), step):
            yield ev("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": text[i:i + step]}})
            await asyncio.sleep(CHUNK_DELAY)
        yield ev("content_block_stop", {"type": "content_block_stop", "index": 0})
        yield ev("message_delta", {"type": "message_delta", "delta": {"stop_reason": "end_turn", "stop_sequence": None}, "usage": {"output_tokens": usage_out}})
        yield ev("message_stop", {"type": "message_stop"})

    return StreamingResponse(gen(), media_type="text/event-stream")


@app.get("/health")
def health():
    return {"ok": True}
