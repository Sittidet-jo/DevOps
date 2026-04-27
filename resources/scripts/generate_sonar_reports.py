#!/usr/bin/env python3
"""
SonarQube Report Generator
PDF + DOCX + XLSX from sonar-report.json
Bilingual: Thai + English
"""
import json, sys, os
from datetime import datetime

from report_utils import (
    load_font, make_pdf_styles, pdf_colors, pdf_base_tbl_style,
    make_pdf_table, pdf_meta_table, pdf_gate_paragraph,
    docx_make_table, docx_add_heading, docx_gate_paragraph, docx_color_cell_text, docx_set_default_font,
    xlsx_styles, xlsx_hcell, xlsx_dcell, xlsx_title_row, xlsx_section_header,
)

def load_report(path: str) -> dict:
    with open(path, encoding="utf-8") as f:
        return json.load(f)

def fmt_pct(v) -> str:
    try:    return f"{float(v or 0):.1f}%"
    except: return "0.0%"

def to_letter(v) -> str:
    return {"1": "A", "2": "B", "3": "C", "4": "D", "5": "E"}.get(str(v or "").replace(".0", ""), "-")

def sev_color(sev: str) -> str:
    return {"CRITICAL": "#C0392B", "HIGH": "#E67E22", "MAJOR": "#D4AC0D",
            "MINOR": "#2E86C1", "INFO": "#7F8C8D", "BLOCKER": "#6C3483"}.get(sev, "#7F8C8D")

def prob_color(prob: str) -> str:
    return {"HIGH": "#C0392B", "MEDIUM": "#E67E22", "LOW": "#2E86C1"}.get(prob, "#7F8C8D")

def qg_cond_label(metric: str) -> str:
    return {
        "new_violations": "New Violations", "new_coverage": "New Coverage",
        "new_duplicated_lines_density": "New Duplications", "new_bugs": "New Bugs",
        "new_vulnerabilities": "New Vulnerabilities", "new_security_hotspots": "New Hotspots",
        "new_code_smells": "New Code Smells", "coverage": "Coverage",
        "duplicated_lines_density": "Duplications", "reliability_rating": "Reliability",
        "security_rating": "Security", "sqale_rating": "Maintainability",
        "security_review_rating": "Security Review",
    }.get(metric, metric)

def fmt_comparator(comparator: str, threshold: str, metric_key: str) -> str:
    sym = {"GT": "≤", "LT": "≥", "GTE": "<", "LTE": ">", "EQ": "=", "NE": "≠"}.get((comparator or "").upper(), comparator or "")
    grade_metrics = {"reliability_rating", "security_rating", "sqale_rating", "security_review_rating"}
    grade = ""
    if metric_key in grade_metrics:
        grade = {"1": "A", "2": "B", "3": "C", "4": "D", "5": "E"}.get(str(threshold), "")
        if grade: grade = f" ({grade})"
    return f"{sym} {threshold}{grade}"

def fmt_actual(actual_val, metric_key: str) -> str:
    val_str = str(actual_val or "")
    grade_metrics = {"reliability_rating", "security_rating", "sqale_rating", "security_review_rating"}
    if metric_key in grade_metrics:
        grade = {"1": "A", "2": "B", "3": "C", "4": "D", "5": "E"}.get(val_str.replace(".0", ""), "")
        if grade: return f"{val_str} ({grade})"
    return val_str

def split_issues(issues: list) -> tuple[list, list]:
    crit = [i for i in issues if i.get("severity", "") in ("CRITICAL", "HIGH", "BLOCKER")]
    rest = [i for i in issues if i.get("severity", "") not in ("CRITICAL", "HIGH", "BLOCKER")]
    return crit, rest

def get_lang_rows(report: dict) -> list:
    by_key = report.get("languages", {}).get("byKey", {})
    if not by_key: return []
    total = sum(float(v) for v in by_key.values()) or 1
    rows  = sorted(by_key.items(), key=lambda x: float(x[1]), reverse=True)
    return [(k, int(float(v)), f"{float(v)/total*100:.1f}%") for k, v in rows]

TH = {
    "title":      "รายงานผลการวิเคราะห์คุณภาพโค้ด / SonarQube Quality Report",
    "summary":    "สรุปผลการวิเคราะห์ / Analysis Summary",
    "qgate_cond": "เงื่อนไข Quality Gate / Quality Gate Conditions",
    "new_code":   "โค้ดใหม่ / New Code Metrics",
    "inventory":  "ขนาดโปรเจกต์ / Code Inventory",
    "lang_dist":  "สัดส่วนภาษา / Language Distribution",
    "hs_detail":  "Security Hotspots รายละเอียด / Detail",
    "issues":     "ปัญหาที่พบ / Issues Found",
    "crit_high":  "Critical & High — รายการ / All",
    "other_all":"Major/Minor — รายการรวม / All",
    "no_issues":  "ไม่พบปัญหา / No issues found",
    "no_hs":      "ไม่พบ Hotspots / No hotspots found",
    "gate_pass":  "✅ PASSED",
    "gate_fail":  "❌ FAILED",
    "project":    "โปรเจกต์ / Project",
    "server":     "Server",
    "scanned":    "สแกนเมื่อ / Scanned At",
    "generated":  "วันที่สร้าง / Generated",
    "repo":       "GitLab Repository",
    "branch":     "Branch",
    "repo_url":   "Repository URL",
    "qgate":      "Quality Gate",
    "ncloc":      "บรรทัดโค้ด (NCLOC)",
    "security":   "ความปลอดภัย / Security",
    "reliability":"Reliability",
    "maintain":   "บำรุงรักษา / Maintainability",
    "coverage":   "Code Coverage",
    "duplication":"Code Duplication",
    "hotspots":   "Security Hotspots",
    "metric":    "Metric",
    "condition": "Condition",
    "threshold": "Threshold",
    "actual":    "Actual",
    "status":    "Status",
    "value":     "Value",
    "rating":    "Rating",
    "inv_name":  "Name",
    "inv_val":   "Value",
    "files":     "Files",
    "functions": "Functions",
    "classes":   "Classes",
    "complexity":"Cyclomatic Complexity",
    "cognitive": "Cognitive Complexity",
    "language":  "Language",
    "lines":     "Lines",
    "percent":   "%",
    "hs_msg":    "Description",
    "hs_comp":   "File",
    "hs_line":   "Line",
    "hs_prob":   "Risk",
    "hs_cat":    "Category",
    "hs_status": "Status",
    "type":      "Type",
    "severity":  "Severity",
    "message":   "Description",
    "component": "File",
    "line":      "Line",
    "effort":    "Effort",
    "tags":      "Tags",
    "new_viol":  "New Violations",
    "new_bugs":  "New Bugs",
    "new_vulns": "New Vulnerabilities",
    "new_cov":   "New Coverage",
    "new_dup":   "New Duplication",
    "new_lines": "New Lines",
    "new_smells":"New Code Smells",
    "new_hs":    "New Hotspots",
}



GATE_COLOR = {"OK": "#1E8449", "ERROR": "#C0392B", "WARN": "#E67E22", "UNKNOWN": "#7F8C8D"}
NOW = datetime.now().strftime("%Y-%m-%d %H:%M")

def generate_pdf(report: dict, out_path: str) -> None:
    from reportlab.lib.pagesizes import A4
    from reportlab.lib import colors
    from reportlab.lib.units import mm
    from reportlab.platypus import (SimpleDocTemplate, Paragraph, Spacer, Table, TableStyle, HRFlowable, CondPageBreak)

    FN, FB = load_font()
    ST = make_pdf_styles(FN, FB); C = pdf_colors()
    sT, sH1, sH2, sN, sS, sB, sHDR = ST["sT"], ST["sH1"], ST["sH2"], ST["sN"], ST["sS"], ST["sB"], ST["sHDR"]

    W, _ = A4; CW = W - 30 * mm
    doc  = SimpleDocTemplate(out_path, pagesize=A4, leftMargin=15*mm, rightMargin=15*mm, topMargin=18*mm, bottomMargin=18*mm)

    m   = report.get("measures", {}); nm  = report.get("newCodeMeasures", {})
    oc  = report.get("openIssueCount", {}); qg = report.get("qualityGate", "UNKNOWN")
    conds = report.get("qualityGateConditions", []); hs = report.get("securityHotspots", [])
    story = []

    story.append(Paragraph(TH["title"], sT))
    story.append(HRFlowable(width="100%", thickness=2, color=C["BLUE"]))
    story.append(Spacer(1, 3*mm))

    repo     = os.environ.get("REPO_PATH", "-")
    branch   = os.environ.get("BRANCH_NAME", "-")
    repo_url = os.environ.get("REPO_URL", "-")

    story.append(pdf_meta_table([
        (TH["scanned"], NOW),
        (TH["project"],   report.get("projectKey", "")),
        (TH["server"],    report.get("sonarHost",  "")),
        (TH["repo"], repo),
        (TH["branch"], branch),
        (TH["repo_url"], repo_url)
    ], [42*mm, CW - 42*mm], C, ST))
    story.append(Spacer(1, 3*mm))

    gate_label = TH["gate_pass"] if qg == "OK" else TH["gate_fail"]
    story.append(pdf_gate_paragraph(f"Quality Gate: {gate_label} ({qg})", GATE_COLOR.get(qg, "#7F8C8D"), FB))
    story.append(Spacer(1, 4*mm))

    if conds:
        story.append(Paragraph(TH["qgate_cond"], sH1))
        cond_data  = []; cond_style = pdf_base_tbl_style(len(conds), C)
        for i, c in enumerate(conds):
            st  = c.get("status", "")
            key = c.get("metricKey", "")
            st_text = "✅ OK" if st == "OK" else ("⚠️ WARN" if st == "WARN" else "❌ ERROR")
            col_hex = "#1E8449" if st == "OK" else "#C0392B"
            cond_data.append([qg_cond_label(key),
                              fmt_comparator(c.get("comparator", ""), c.get("errorThreshold", ""), key),
                              fmt_actual(c.get("actualValue", ""), key),
                              f'<font color="{col_hex}"><b>{st_text}</b></font>'])
        ct = Table(
            [[Paragraph(h, ST["sHDR"]) for h in [TH["condition"], TH["threshold"], TH["actual"], TH["status"]]]] +
            [[Paragraph(str(x), sS) for x in row] for row in cond_data],
            colWidths=[72*mm, 36*mm, 26*mm, CW - 134*mm],
        )
        ct.setStyle(TableStyle(cond_style)); story.append(ct); story.append(Spacer(1, 3*mm))

    story.append(Paragraph(TH["summary"], sH1))
    story.append(make_pdf_table([TH["metric"], TH["value"], TH["rating"]], [
        (TH["security"],    f"{oc.get('VULNERABILITY', 0)} vulns",  to_letter(m.get("security_rating"))),
        (TH["reliability"], f"{oc.get('BUG', 0)} bugs",             to_letter(m.get("reliability_rating"))),
        (TH["maintain"],    f"{oc.get('CODE_SMELL', 0)} smells",    to_letter(m.get("sqale_rating"))),
        (TH["coverage"],    fmt_pct(m.get("coverage")),             f"on {m.get('lines_to_cover', '0')} lines"),
        (TH["duplication"], fmt_pct(m.get("duplicated_lines_density")), f"{m.get('duplicated_blocks', '0')} blocks"),
        (TH["hotspots"],    f"{m.get('security_hotspots', '0')} total", f"{m.get('security_hotspots_reviewed', '0')} reviewed"),
    ], [80*mm, 54*mm, CW - 134*mm], ST, C))
    story.append(Spacer(1, 3*mm))

    if nm:
        story.append(Paragraph(TH["new_code"], sH1))
        story.append(make_pdf_table([TH["metric"], TH["value"]], [
            (TH["new_viol"],  nm.get("new_violations", "0")),
            (TH["new_bugs"],  nm.get("new_bugs", "0")),
            (TH["new_vulns"], nm.get("new_vulnerabilities", "0")),
            (TH["new_smells"],nm.get("new_code_smells", "0")),
            (TH["new_cov"],   fmt_pct(nm.get("new_coverage"))),
            (TH["new_dup"],   fmt_pct(nm.get("new_duplicated_lines_density"))),
            (TH["new_lines"], nm.get("new_lines", "0")),
            (TH["new_hs"],    nm.get("new_security_hotspots", "0")),
        ], [100*mm, CW - 100*mm], ST, C))
        story.append(Spacer(1, 3*mm))

    story.append(CondPageBreak(80*mm))
    story.append(Paragraph(TH["inventory"], sH1))
    cw4 = [CW / 4] * 4
    inv_header = [Paragraph(h, ST["sHDR"]) for h in [TH["inv_name"], TH["inv_val"], TH["inv_name"], TH["inv_val"]]]
    inv_rows = [
        (TH["ncloc"],      m.get("ncloc", "0"),       TH["files"],    m.get("files", "0")),
        (TH["functions"],  m.get("functions", "0"),    TH["classes"],  m.get("classes", "0")),
        (TH["complexity"], m.get("complexity", "0"),   TH["cognitive"],m.get("cognitive_complexity", "0")),
    ]
    inv_data = [inv_header] + [[Paragraph(str(c), sB if i % 2 == 0 else sS) for i, c in enumerate(row)] for row in inv_rows]
    it = Table(inv_data, colWidths=cw4)
    inv_style = [
        ("BACKGROUND",  (0, 0), (-1, 0),  C["BLUE"]), ("TEXTCOLOR",   (0, 0), (-1, 0),  C["WHT"]),
        ("BACKGROUND",  (0, 1), (0, -1),  C["LBLU"]), ("BACKGROUND",  (2, 1), (2, -1),  C["LBLU"]),
        ("GRID",        (0, 0), (-1, -1), 0.4, C["GRD"]), ("LEFTPADDING", (0, 0), (-1, -1), 5),
        ("TOPPADDING",  (0, 0), (-1, -1), 3), ("BOTTOMPADDING",(0,0), (-1, -1), 3),
    ]
    it.setStyle(TableStyle(inv_style)); story.append(it); story.append(Spacer(1, 3*mm))

    lang_rows = get_lang_rows(report)
    if lang_rows:
        story.append(Paragraph(TH["lang_dist"], sH1))
        story.append(make_pdf_table([TH["language"], TH["lines"], TH["percent"]],
                                    [[k, str(v), p] for k, v, p in lang_rows],
                                    [80*mm, 50*mm, CW - 130*mm], ST, C))
        story.append(Spacer(1, 3*mm))

    story.append(CondPageBreak(80*mm))
    story.append(Paragraph(TH["hs_detail"], sH1))
    if not hs:
        story.append(Paragraph(TH["no_hs"], sN))
    else:
        hs_data  = []; hs_style = pdf_base_tbl_style(len(hs), C)
        for i, h in enumerate(hs):
            comp = str(h.get("component", "")).split(":")[-1]
            prob = h.get("vulnerabilityProbability", "")
            pc = prob_color(prob)
            hs_data.append([f'<font color="{pc}"><b>{prob}</b></font>', h.get("message", "")[:90],
                            comp[-35:] if len(comp) > 35 else comp,
                            str(h.get("line", "") or ""), h.get("securityCategory", ""), h.get("status", "")])
        hst = Table(
            [[Paragraph(h, ST["sHDR"]) for h in [TH["hs_prob"], TH["hs_msg"], TH["hs_comp"], TH["hs_line"], TH["hs_cat"], TH["hs_status"]]]] +
            [[Paragraph(str(x), sS) for x in row] for row in hs_data],
            colWidths=[22*mm, 55*mm, 38*mm, 18*mm, 22*mm, CW - 155*mm],
        )
        hst.setStyle(TableStyle(hs_style)); story.append(hst)
    story.append(Spacer(1, 4*mm))

    story.append(CondPageBreak(80*mm))
    story.append(Paragraph(TH["issues"], sH1))
    crit_high, other = split_issues(report.get("importantIssues", []))

    def iss_table(iss_list: list, label: str) -> None:
        story.append(Paragraph(f"<b>{label}</b> ({len(iss_list)} items)", sN))
        story.append(Spacer(1, 1*mm))
        if not iss_list:
            story.append(Paragraph(TH["no_issues"], sS)); story.append(Spacer(1, 3*mm)); return
        i_style = pdf_base_tbl_style(len(iss_list), C); i_data = []
        for i, iss in enumerate(iss_list):
            comp = str(iss.get("component", "")).split(":")[-1]
            msg  = str(iss.get("message", ""))
            tags = ", ".join(iss.get("tags", "") or [])
            sc = sev_color(iss.get("severity", ""))
            i_data.append([iss.get("type", ""), f'<font color="{sc}"><b>{iss.get("severity", "")}</b></font>',
                           msg[:78] + "…" if len(msg) > 78 else msg,
                           comp[-28:] if len(comp) > 28 else comp,
                           str(iss.get("line", "") or ""), iss.get("effort", ""),
                           tags[:25] + "…" if len(tags) > 25 else tags])
        t = Table(
            [[Paragraph(h, ST["sHDR"]) for h in [TH["type"], TH["severity"], TH["message"], TH["component"], TH["line"], TH["effort"], TH["tags"]]]] +
            [[Paragraph(str(x), sS) for x in row] for row in i_data],
            colWidths=[20*mm, 17*mm, 54*mm, 34*mm, 14*mm, 16*mm, CW - 155*mm],
        )
        t.setStyle(TableStyle(i_style)); story.append(t); story.append(Spacer(1, 4*mm))

    iss_table(crit_high, TH["crit_high"])
    story.append(CondPageBreak(80*mm))
    iss_table(other,     TH["other_all"])
    doc.build(story)

def generate_docx(report: dict, out_path: str) -> None:
    from docx import Document
    from docx.shared import Pt, RGBColor, Cm
    from docx.enum.text import WD_ALIGN_PARAGRAPH

    TW = 17.0
    doc = Document()
    docx_set_default_font(doc, "Arial")
    for sec in doc.sections:
        sec.top_margin = sec.bottom_margin = Cm(2)
        sec.left_margin = sec.right_margin = Cm(2)

    m   = report.get("measures", {}); nm  = report.get("newCodeMeasures", {})
    oc  = report.get("openIssueCount", {}); qg  = report.get("qualityGate", "UNKNOWN")
    conds = report.get("qualityGateConditions", []); hs = report.get("securityHotspots", [])

    t = doc.add_heading(TH["title"], 0); t.alignment = WD_ALIGN_PARAGRAPH.CENTER
    for r in t.runs: r.font.color.rgb = RGBColor.from_string("1A5276")

    repo     = os.environ.get("REPO_PATH", "-")
    branch   = os.environ.get("BRANCH_NAME", "-")
    repo_url = os.environ.get("REPO_URL", "-")

    docx_make_table(doc, [], [
        [TH["scanned"], NOW],
        [TH["project"],  report.get("projectKey", "")],
        [TH["server"],   report.get("sonarHost", "")],
        [TH["repo"], repo],
        [TH["branch"], branch],
        [TH["repo_url"], repo_url]
    ], [4.5, TW - 4.5])
    doc.add_paragraph()

    gate_hex = GATE_COLOR.get(qg, "#7F8C8D").lstrip("#")
    gate_label = TH["gate_pass"] if qg == "OK" else TH["gate_fail"]
    docx_gate_paragraph(doc, f"Quality Gate: {gate_label} ({qg})", gate_hex)
    doc.add_paragraph()

    if conds:
        docx_add_heading(doc, TH["qgate_cond"])
        t_cond = docx_make_table(doc,
            [TH["condition"], TH["threshold"], TH["actual"], TH["status"]],
            [[qg_cond_label(c.get("metricKey", "")),
              fmt_comparator(c.get("comparator", ""), c.get("errorThreshold", ""), c.get("metricKey", "")),
              fmt_actual(c.get("actualValue", ""), c.get("metricKey", "")),
              "✅ OK" if c.get("status") == "OK" else ("⚠️ WARN" if c.get("status") == "WARN" else "❌ ERROR")]
             for c in conds], [7.5, 3.5, 2.5, TW - 13.5])
        for i, c in enumerate(conds):
            col_hex = "1E8449" if c.get("status") == "OK" else "C0392B"
            docx_color_cell_text(t_cond, i + 1, 3, col_hex)
        doc.add_paragraph()

    docx_add_heading(doc, TH["summary"])
    docx_make_table(doc, [TH["metric"], TH["value"], TH["rating"]], [
        (TH["security"],    f"{oc.get('VULNERABILITY', 0)} vulns",  to_letter(m.get("security_rating"))),
        (TH["reliability"], f"{oc.get('BUG', 0)} bugs",             to_letter(m.get("reliability_rating"))),
        (TH["maintain"],    f"{oc.get('CODE_SMELL', 0)} smells",    to_letter(m.get("sqale_rating"))),
        (TH["coverage"],    fmt_pct(m.get("coverage")),             f"on {m.get('lines_to_cover', '0')} lines"),
        (TH["duplication"], fmt_pct(m.get("duplicated_lines_density")), f"{m.get('duplicated_blocks', '0')} blocks"),
        (TH["hotspots"],    f"{m.get('security_hotspots', '0')} total", f"{m.get('security_hotspots_reviewed', '0')} reviewed"),
    ], [8.5, 5.5, TW - 14.0])
    doc.add_paragraph()

    if nm:
        docx_add_heading(doc, TH["new_code"])
        docx_make_table(doc, [TH["metric"], TH["value"]], [
            (TH["new_viol"],  nm.get("new_violations", "0")), (TH["new_bugs"],  nm.get("new_bugs", "0")),
            (TH["new_vulns"], nm.get("new_vulnerabilities", "0")), (TH["new_smells"],nm.get("new_code_smells", "0")),
            (TH["new_cov"],   fmt_pct(nm.get("new_coverage"))), (TH["new_dup"],   fmt_pct(nm.get("new_duplicated_lines_density"))),
            (TH["new_lines"], nm.get("new_lines", "0")), (TH["new_hs"],    nm.get("new_security_hotspots", "0")),
        ], [10.0, TW - 10.0])
        doc.add_paragraph()

    docx_add_heading(doc, TH["inventory"])
    docx_make_table(doc, [TH["inv_name"], TH["inv_val"], TH["inv_name"], TH["inv_val"]], [
        [TH["ncloc"],      m.get("ncloc", "0"),      TH["files"],    m.get("files", "0")],
        [TH["functions"],  m.get("functions", "0"),  TH["classes"],  m.get("classes", "0")],
        [TH["complexity"], m.get("complexity", "0"), TH["cognitive"],m.get("cognitive_complexity", "0")],
    ], [4.5, 4.0, 4.5, TW - 13.0])
    doc.add_paragraph()

    lang_rows = get_lang_rows(report)
    if lang_rows:
        docx_add_heading(doc, TH["lang_dist"])
        docx_make_table(doc, [TH["language"], TH["lines"], TH["percent"]],
                        [[k, str(v), p] for k, v, p in lang_rows], [8.0, 5.0, TW - 13.0])
        doc.add_paragraph()

    doc.add_page_break(); docx_add_heading(doc, TH["hs_detail"])
    if not hs:
        doc.add_paragraph(TH["no_hs"])
    else:
        t_hs = docx_make_table(doc,
            [TH["hs_prob"], TH["hs_msg"], TH["hs_comp"], TH["hs_line"], TH["hs_cat"], TH["hs_status"]],
            [[h.get("vulnerabilityProbability", ""), h.get("message", ""),
              str(h.get("component", "")).split(":")[-1], str(h.get("line", "") or ""),
              h.get("securityCategory", ""), h.get("status", "")] for h in hs],
            [2.5, 5.5, 3.5, 2.0, 2.0, TW - 15.5])
        for i, h in enumerate(hs):
            docx_color_cell_text(t_hs, i + 1, 0, prob_color(h.get("vulnerabilityProbability", "")))
    doc.add_paragraph()

    doc.add_page_break();
    docx_add_heading(doc, TH["issues"])
    crit_high, other = split_issues(report.get("importantIssues", []))

    def add_iss(iss_list: list, label: str) -> None:
        p = doc.add_paragraph(); r = p.add_run(f"{label} ({len(iss_list)} items)")
        r.bold = True; r.font.size = Pt(10)
        if not iss_list: doc.add_paragraph(TH["no_issues"]); return
        t_iss = docx_make_table(doc,
            [TH["type"], TH["severity"], TH["message"], TH["component"], TH["line"], TH["effort"], TH["tags"]],
            [[iss.get("type", ""), iss.get("severity", ""), iss.get("message", ""),
              str(iss.get("component", "")).split(":")[-1], str(iss.get("line", "") or ""),
              iss.get("effort", ""), ", ".join(iss.get("tags", "") or [])] for iss in iss_list],
            [2.2, 2.0, 5.8, 3.5, 1.6, 1.8, TW - 16.9])
        for i, iss in enumerate(iss_list):
            docx_color_cell_text(t_iss, i + 1, 1, sev_color(iss.get("severity", "")))
        doc.add_paragraph()
    
    add_iss(crit_high, TH["crit_high"]); doc.add_page_break(); add_iss(other, TH["other_all"])
    doc.save(out_path)

def generate_xlsx(report: dict, out_path: str) -> None:
    from openpyxl import Workbook
    from openpyxl.styles import Font
    
    wb = Workbook()
    m   = report.get("measures", {}); nm  = report.get("newCodeMeasures", {})
    oc  = report.get("openIssueCount", {}); qg  = report.get("qualityGate", "UNKNOWN")
    conds = report.get("qualityGateConditions", []); hs = report.get("securityHotspots", [])
    S   = xlsx_styles()

    ws1 = wb.active; ws1.title = "📊 Summary"
    xlsx_title_row(ws1, TH["title"], S, end_col=6)

    repo     = os.environ.get("REPO_PATH", "-")
    branch   = os.environ.get("BRANCH_NAME", "-")
    repo_url = os.environ.get("REPO_URL", "-")

    for i, (k, v) in enumerate([(TH["scanned"], NOW),
                                 (TH["project"], report.get("projectKey", "")),
                                 (TH["server"],  report.get("sonarHost", "")),
                                 (TH["repo"], repo),
                                 (TH["branch"], branch),
                                 (TH["repo_url"], repo_url),
                                 (TH["qgate"], f"{'✅ PASSED' if qg == 'OK' else '❌ FAILED'} ({qg})")], start=2):
        c1 = ws1.cell(row=i, column=1, value=k); c1.font = S["BBLUE"]; c1.fill = S["LFILL"]; c1.border = S["BDR"]; c1.alignment = S["LFT"]
        ws1.merge_cells(f"B{i}:F{i}"); c2 = ws1.cell(row=i, column=2, value=v); c2.font = S["NRM"]; c2.border = S["BDR"]; c2.alignment = S["LFT"]

    row = 10
    if conds:
        xlsx_section_header(ws1, row, TH["qgate_cond"], S); row += 1
        for col, hdr in enumerate([TH["condition"], TH["threshold"], TH["actual"], TH["status"]], 1): xlsx_hcell(ws1, row, col, hdr, S)
        row += 1
        for i, c in enumerate(conds):
            alt = i % 2 == 0; st = c.get("status", "")
            xlsx_dcell(ws1, row, 1, qg_cond_label(c.get("metricKey", "")), S, alt, bold=True, align=S["LFT"])
            xlsx_dcell(ws1, row, 2, fmt_comparator(c.get("comparator", ""), c.get("errorThreshold", ""), c.get("metricKey", "")), S, alt)
            xlsx_dcell(ws1, row, 3, fmt_actual(c.get("actualValue", ""), c.get("metricKey", "")), S, alt)  
            sc = "1E8449" if st == "OK" else "C0392B"
            xlsx_dcell(ws1, row, 4, "✅ OK" if st == "OK" else ("⚠️ WARN" if st == "WARN" else "❌ ERROR"), S, alt, bold=True, color=sc); row += 1
        row += 1

    xlsx_section_header(ws1, row, TH["summary"], S); row += 1
    for col, hdr in enumerate([TH["metric"], TH["value"], TH["rating"]], 1): xlsx_hcell(ws1, row, col, hdr, S)
    row += 1
    for i, (a, b, c) in enumerate([
        (TH["security"],    f"{oc.get('VULNERABILITY', 0)} vulns",  to_letter(m.get("security_rating"))),
        (TH["reliability"], f"{oc.get('BUG', 0)} bugs",             to_letter(m.get("reliability_rating"))),
        (TH["maintain"],    f"{oc.get('CODE_SMELL', 0)} smells",    to_letter(m.get("sqale_rating"))),
        (TH["coverage"],    fmt_pct(m.get("coverage")),             f"on {m.get('lines_to_cover', '0')} lines"),
        (TH["duplication"], fmt_pct(m.get("duplicated_lines_density")), f"{m.get('duplicated_blocks', '0')} blocks"),
        (TH["hotspots"],    f"{m.get('security_hotspots', '0')} total", f"{m.get('security_hotspots_reviewed', '0')} reviewed"),
    ]):
        alt = i % 2 == 0
        xlsx_dcell(ws1, row, 1, a, S, alt, bold=True, align=S["LFT"]); xlsx_dcell(ws1, row, 2, b, S, alt); xlsx_dcell(ws1, row, 3, c, S, alt); row += 1
    row += 1

    if nm:
        xlsx_section_header(ws1, row, TH["new_code"], S); row += 1
        for col, hdr in enumerate([TH["metric"], TH["value"]], 1): xlsx_hcell(ws1, row, col, hdr, S)
        row += 1
        for i, (k, v) in enumerate([
            (TH["new_viol"],  nm.get("new_violations", "0")), (TH["new_bugs"], nm.get("new_bugs", "0")),
            (TH["new_vulns"], nm.get("new_vulnerabilities", "0")), (TH["new_smells"], nm.get("new_code_smells", "0")),
            (TH["new_cov"],   fmt_pct(nm.get("new_coverage"))), (TH["new_dup"], fmt_pct(nm.get("new_duplicated_lines_density"))),
            (TH["new_lines"], nm.get("new_lines", "0")), (TH["new_hs"], nm.get("new_security_hotspots", "0")),
        ]):
            alt = i % 2 == 0; xlsx_dcell(ws1, row, 1, k, S, alt, bold=True, align=S["LFT"]); xlsx_dcell(ws1, row, 2, v, S, alt); row += 1
        row += 1

    xlsx_section_header(ws1, row, TH["inventory"], S); row += 1
    for col, hdr in enumerate([TH["inv_name"], TH["inv_val"], TH["inv_name"], TH["inv_val"]], 1): xlsx_hcell(ws1, row, col, hdr, S)
    row += 1
    for a, b, c, d in [(TH["ncloc"], m.get("ncloc", "0"), TH["files"], m.get("files", "0")),
                        (TH["functions"], m.get("functions", "0"), TH["classes"], m.get("classes", "0")),
                        (TH["complexity"], m.get("complexity", "0"), TH["cognitive"], m.get("cognitive_complexity", "0"))]:
        for ci, (val, bld) in enumerate([(a, True), (b, False), (c, True), (d, False)], 1):
            cell = ws1.cell(row=row, column=ci, value=val); cell.font = Font(bold=bld, name="Arial", size=9)
            cell.fill = S["LFILL"] if bld else S["WFILL"]; cell.border = S["BDR"]; cell.alignment = S["LFT"]
        row += 1
    row += 1

    lang_rows = get_lang_rows(report)
    if lang_rows:
        xlsx_section_header(ws1, row, TH["lang_dist"], S); row += 1
        for col, hdr in enumerate([TH["language"], TH["lines"], TH["percent"]], 1): xlsx_hcell(ws1, row, col, hdr, S)
        row += 1
        for i, (lang, lines, pct) in enumerate(lang_rows):
            alt = i % 2 == 0
            xlsx_dcell(ws1, row, 1, lang, S, alt, bold=True, align=S["LFT"])
            xlsx_dcell(ws1, row, 2, lines, S, alt); xlsx_dcell(ws1, row, 3, pct, S, alt); row += 1
    ws1.column_dimensions["A"].width = 32; ws1.column_dimensions["B"].width = 26; ws1.column_dimensions["C"].width = 18

    ws2 = wb.create_sheet("🛡️ Hotspots")
    xlsx_title_row(ws2, f"{TH['hs_detail']} ({len(hs)} items)", S, end_col=6)
    for col, (h, w) in enumerate(zip([TH["hs_prob"], TH["hs_msg"], TH["hs_comp"], TH["hs_line"], TH["hs_cat"], TH["hs_status"]], [14, 55, 38, 10, 28, 16]), 1): 
        xlsx_hcell(ws2, 2, col, h, S, w)
    if not hs: ws2.cell(row=3, column=1, value=TH["no_hs"]).font = S["NRM"]
    else:
        for i, h in enumerate(hs):
            r = i + 3; alt = i % 2 == 0; comp = str(h.get("component", "")).split(":")[-1]
            prob = h.get("vulnerabilityProbability", ""); pc = prob_color(prob).lstrip("#")
            xlsx_dcell(ws2, r, 1, prob, S, alt, bold=True, color=pc)
            xlsx_dcell(ws2, r, 2, h.get("message", ""),        S, alt, align=S["LFT"])
            xlsx_dcell(ws2, r, 3, comp,                        S, alt, align=S["LFT"])
            xlsx_dcell(ws2, r, 4, h.get("line", "") or "",     S, alt)
            xlsx_dcell(ws2, r, 5, h.get("securityCategory", ""),S, alt, align=S["LFT"])
            xlsx_dcell(ws2, r, 6, h.get("status", ""),         S, alt)
            ws2.row_dimensions[r].height = 28

    all_iss = report.get("importantIssues", []); crit_high, other = split_issues(all_iss)

    def write_iss_sheet(ws, iss_list: list, label: str) -> None:
        xlsx_title_row(ws, label, S, end_col=7)
        for col, (h, w) in enumerate(zip([TH["type"], TH["severity"], TH["message"], TH["component"], TH["line"], TH["effort"], TH["tags"]], [16, 14, 52, 36, 13, 15, 22]), 1): 
            xlsx_hcell(ws, 2, col, h, S, w)
        if not iss_list: ws.cell(row=3, column=1, value=TH["no_issues"]).font = S["NRM"]; return
        for i, iss in enumerate(iss_list):
            r = i + 3; alt = i % 2 == 0; comp = str(iss.get("component", "")).split(":")[-1]
            tags = ", ".join(iss.get("tags", "") or ""); sev = iss.get("severity", ""); sc = sev_color(sev).lstrip("#")
            xlsx_dcell(ws, r, 1, iss.get("type", ""), S, alt, align=S["LFT"])
            xlsx_dcell(ws, r, 2, sev,                 S, alt, bold=True, color=sc)
            xlsx_dcell(ws, r, 3, iss.get("message", ""), S, alt, align=S["LFT"])
            xlsx_dcell(ws, r, 4, comp,                S, alt, align=S["LFT"])
            xlsx_dcell(ws, r, 5, iss.get("line", "") or "", S, alt)
            xlsx_dcell(ws, r, 6, iss.get("effort", ""),     S, alt)
            xlsx_dcell(ws, r, 7, tags,                S, alt, align=S["LFT"])
            ws.row_dimensions[r].height = 28

    ws3 = wb.create_sheet("🔴 Critical & High"); write_iss_sheet(ws3, crit_high, f"{TH['crit_high']} ({len(crit_high)} items)")
    ws4 = wb.create_sheet("🟡 Major & Minor");   write_iss_sheet(ws4, other,     f"{TH['other_all']} ({len(other)} items)")
    wb.save(out_path)

def main():
    json_path = sys.argv[1] if len(sys.argv) > 1 else "reports/sonar-report.json"
    out_dir   = sys.argv[2] if len(sys.argv) > 2 else os.path.dirname(json_path) or "reports"

    if not os.path.exists(json_path):
        print(f"[ERROR] File not found: {json_path}", file=sys.stderr); sys.exit(1)
    os.makedirs(out_dir, exist_ok=True)

    report  = load_report(json_path)
    project_name = os.environ.get("PROJECT_NAME", "")
    deploy_env   = os.environ.get("DEPLOY_ENV", "")
    date = datetime.now().strftime("%Y%m%d")

    if project_name and deploy_env:
        base = f"sonar-{project_name}-{deploy_env}-{date}"
    else:
        project = report.get("projectKey", "sonar").replace("/", "-")
        base = f"sonar-{project}_{date}"
    print(f"[INFO] Generating SonarQube reports for: {project_name or project}")
    generate_pdf (report, os.path.join(out_dir, f"{base}.pdf"))
    generate_docx(report, os.path.join(out_dir, f"{base}.docx"))
    generate_xlsx(report, os.path.join(out_dir, f"{base}.xlsx"))

if __name__ == "__main__":
    main()