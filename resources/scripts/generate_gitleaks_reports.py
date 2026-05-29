#!/usr/bin/env python3
"""
Gitleaks Secret Scan Report Generator
PDF + DOCX + XLSX from gitleaks-report.json
Bilingual: Thai + English
"""
import json, sys, os
from datetime import datetime
from collections import defaultdict

from report_utils import (
    load_font, make_pdf_styles, pdf_colors, pdf_base_tbl_style,
    make_pdf_table, pdf_meta_table, pdf_gate_paragraph,
    docx_make_table, docx_add_heading, docx_gate_paragraph,docx_color_cell_text, docx_set_default_font,
    xlsx_styles, xlsx_hcell, xlsx_dcell, xlsx_title_row, xlsx_section_header,
)

# ══════════════════════════════════════════════════════════════════════════════
# Domain helpers
# ══════════════════════════════════════════════════════════════════════════════

def load_report(path: str) -> list:
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    return data if isinstance(data, list) else []

def mask_secret(secret) -> str:
    if not secret: return ""
    s = str(secret).replace("\n", " ").strip()
    if len(s) <= 6: return "*" * len(s)
    return s[:6] + "*" * min(20, len(s) - 6) + "…"

def rule_severity(rule_id: str) -> str:
    r = (rule_id or "").lower()
    if any(x in r for x in ["private-key", "rsa-private-key", "aws-access-token", "github-pat",
                              "gitlab-pat", "gcp-service-account", "azure-client-secret",
                              "stripe-secret-key", "hashicorp-vault-token", "ssh-private-key"]):
        return "CRITICAL"
    if any(x in r for x in ["slack-bot-token", "slack-api-token", "slack-webhook", "github-oauth",
                              "github-app-token", "twilio-api-key", "sendgrid-api-token",
                              "mailchimp-api-key", "jwt"]):
        return "HIGH"
    return "MEDIUM"

def sev_color(sev: str) -> str:
    return {"CRITICAL": "#C0392B", "HIGH": "#E67E22", "MEDIUM": "#D4AC0D", "LOW": "#2E86C1"}.get(sev, "#7F8C8D")

def parse_report(findings: list) -> dict:
    by_rule = defaultdict(int); by_file = defaultdict(int); by_sev = defaultdict(int); enriched = []
    for f in findings:
        rule_id = f.get("RuleID", "unknown"); sev = rule_severity(rule_id)
        by_rule[rule_id] += 1; by_file[f.get("File", "unknown")] += 1; by_sev[sev] += 1
        enriched.append({
            "rule_id":     rule_id, "severity": sev, "description": f.get("Description", ""),
            "file":        f.get("File", ""), "start_line": f.get("StartLine", ""),
            "end_line":    f.get("EndLine", ""), "secret": mask_secret(f.get("Secret", "")),
            "match":       mask_secret(f.get("Match", "")), "entropy": f"{f.get('Entropy', 0):.4f}",
            "author":      f.get("Author", "") or "-", "commit": f.get("Commit", "") or "-",
            "fingerprint": f.get("Fingerprint", ""), "tags": ", ".join(f.get("Tags", []) or []) or "-",
        })
    so = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3}
    enriched.sort(key=lambda x: (so.get(x["severity"], 9), x["rule_id"]))
    return {
        "total":      len(findings), "by_sev": dict(by_sev),
        "by_rule":    dict(sorted(by_rule.items(), key=lambda x: -x[1])),
        "by_file":    dict(sorted(by_file.items(), key=lambda x: -x[1])),
        "findings":   enriched, "scanned_at": datetime.now().strftime("%Y-%m-%d %H:%M"),
    }

# ══════════════════════════════════════════════════════════════════════════════
# Strings
# ══════════════════════════════════════════════════════════════════════════════

TH = {
    "title":      "รายงานผลการตรวจสอบ Secret Leak / Gitleaks Scan Report",
    "summary":    "สรุปผล / Summary",
    "by_sev":     "แบ่งตามระดับความรุนแรง / By Severity",
    "by_rule":    "แบ่งตามประเภท / By Rule",
    "by_file":    "แบ่งตามไฟล์ / By File",
    "findings":   "รายละเอียด Secret / Findings Detail",
    "no_finding": "ไม่พบ Secret / No secrets detected",
    "gate_pass":  "✅ ไม่พบ Secret Leak / No Secrets Found",
    "gate_fail":  "❌ พบ Secret Leak — แก้ไขด่วน / Secrets Found! Immediate Action Required",
    "note":       "⚠️ Secret ถูก mask — ดูรายละเอียดใน gitleaks-report.json",
    "add_detail": "รายละเอียดเพิ่มเติม / Additional Details",
    "scanned":    "สแกนเวลา / Scanned At",
    "total":      "Secret รวม / Total Secrets Found",
    "repo":       "GitLab Repository",
    "branch":     "Branch",
    "repo_url":   "Repository URL",
    "severity":    "Severity",
    "count":       "Count",
    "rule":        "Rule",
    "file":        "File",
    "rule_id":     "Rule ID",
    "description": "Description",
    "line":        "Line",
    "secret":      "Secret (masked)",
    "entropy":     "Entropy",
    "author":      "Author",
    "commit":      "Commit",
    "fingerprint": "Fingerprint",
    "tags":        "Tags",
}


# ══════════════════════════════════════════════════════════════════════════════
# PDF
# ══════════════════════════════════════════════════════════════════════════════

def generate_pdf(data: dict, out_path: str) -> None:
    from reportlab.lib.pagesizes import A4
    from reportlab.lib import colors
    from reportlab.lib.units import mm
    from reportlab.platypus import (SimpleDocTemplate, Paragraph, Spacer,
                                    Table, TableStyle, HRFlowable, PageBreak)

    FN, FB = load_font()
    ST = make_pdf_styles(FN, FB); C = pdf_colors()
    sT, sH1, sH2, sN, sS, sB, sNote, sHDR = (ST["sT"], ST["sH1"], ST["sH2"],
                                             ST["sN"], ST["sS"], ST["sB"], ST["sNote"], ST["sHDR"])

    W, _ = A4; CW = W - 30 * mm
    doc = SimpleDocTemplate(out_path, pagesize=A4,
                            leftMargin=15*mm, rightMargin=15*mm,
                            topMargin=18*mm,  bottomMargin=18*mm)

    findings = data["findings"]; has_leak = data["total"] > 0; story = []

    story.append(Paragraph(TH["title"], sT))
    story.append(HRFlowable(width="100%", thickness=2,
                            color=colors.HexColor("#C0392B") if has_leak else C["BLUE"]))
    story.append(Spacer(1, 3*mm))

    meta_kv = [(TH["scanned"], data["scanned_at"])]
    if data.get("repo"):     meta_kv.append((TH["repo"],     data["repo"]))
    if data.get("branch"):   meta_kv.append((TH["branch"],   data["branch"]))
    if data.get("repo_url"): meta_kv.append((TH["repo_url"], data["repo_url"]))
    story.append(pdf_meta_table(meta_kv, [42*mm, CW - 42*mm], C, ST))
    story.append(Spacer(1, 3*mm))

    gate_hex = "#C0392B" if has_leak else "#1E8449"
    story.append(pdf_gate_paragraph(TH["gate_fail"] if has_leak else TH["gate_pass"], gate_hex, FB))
    story.append(Spacer(1, 4*mm))

    if not has_leak:
        story.append(Paragraph(TH["no_finding"], sN))
        doc.build(story); return

    story.append(Paragraph(TH["note"], sNote))
    story.append(Paragraph(TH["summary"], sH1))

    # Total banner
    tot_tbl = Table([[Paragraph(TH["total"], sB), Paragraph(str(data["total"]), sB)]],
                    colWidths=[100*mm, CW - 100*mm])
    tot_tbl.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), C["RED"]),
        ("GRID",       (0, 0), (-1, -1), 0.4, C["GRD"]),
        ("LEFTPADDING",(0, 0), (-1, -1), 5),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING",(0, 0),(-1, -1), 4),
    ]))
    story.append(tot_tbl); story.append(Spacer(1, 3*mm))

    # By severity
    story.append(Paragraph(TH["by_sev"], sH2))
    sev_rows = [(sev, str(data["by_sev"].get(sev, 0)))
                for sev in ["CRITICAL", "HIGH", "MEDIUM", "LOW"] if data["by_sev"].get(sev, 0) > 0]
    sev_style = pdf_base_tbl_style(len(sev_rows), C)
    for i, (sev, _) in enumerate(sev_rows):
        c = colors.HexColor(sev_color(sev))
        sev_style += [("TEXTCOLOR", (0, i+1), (0, i+1), c), ("FONTNAME", (0, i+1), (0, i+1), FB)]
    st = Table(
        [[Paragraph(TH["severity"], sHDR), Paragraph(TH["count"], sHDR)]] +
        [[Paragraph(f'<font color="{sev_color(s)}"><b>{s}</b></font>', sS), Paragraph(c, sS)] for s, c in sev_rows],
        colWidths=[100*mm, CW - 100*mm],
    )
    st.setStyle(TableStyle(sev_style)); story.append(st); story.append(Spacer(1, 3*mm))

    # By rule / by file
    story.append(Paragraph(TH["by_rule"], sH2))
    story.append(make_pdf_table([TH["rule"], TH["count"]],
                                [(r, str(c)) for r, c in list(data["by_rule"].items())[:15]],
                                [CW - 30*mm, 30*mm], ST, C))
    story.append(Spacer(1, 3*mm))

    story.append(Paragraph(TH["by_file"], sH2))
    story.append(make_pdf_table([TH["file"], TH["count"]],
                                [(f, str(c)) for f, c in list(data["by_file"].items())[:15]],
                                [CW - 30*mm, 30*mm], ST, C))

    # Findings detail
    story.append(PageBreak())
    story.append(Paragraph(TH["findings"], sH1))
    story.append(Paragraph(TH["note"], sNote)); story.append(Spacer(1, 2*mm))

    hdrs = [TH["severity"], TH["rule_id"], TH["file"], TH["line"], TH["secret"], TH["entropy"]]
    cws  = [16*mm, 32*mm, 44*mm, 14*mm, 44*mm, CW - 150*mm]
    f_style = pdf_base_tbl_style(len(findings), C)
    for i, f in enumerate(findings):
        c = colors.HexColor(sev_color(f["severity"]))
        f_style += [("TEXTCOLOR", (0, i+1), (0, i+1), c), ("FONTNAME", (0, i+1), (0, i+1), FB)]
    rows = []
    for f in findings:
        fs = f["file"]; fs = "…" + fs[-34:] if len(fs) > 35 else fs
        ls = str(f["start_line"])
        if f["end_line"] and f["end_line"] != f["start_line"]: ls += f"-{f['end_line']}"
        sc = sev_color(f["severity"])
        rows.append([f'<font color="{sc}"><b>{f["severity"]}</b></font>', f["rule_id"], fs, ls, f["secret"], f["entropy"]])
    tbl = Table(
        [[Paragraph(h, sHDR) for h in hdrs]] +
        [[Paragraph(str(c), sS) for c in row] for row in rows],
        colWidths=cws,
    )
    tbl.setStyle(TableStyle(f_style)); story.append(tbl); story.append(Spacer(1, 3*mm))

    # Additional details
    story.append(Paragraph(TH["add_detail"], sH2))
    d_rows = [[f["rule_id"],
               f["description"][:100] + "…" if len(f["description"]) > 100 else f["description"],
               f["fingerprint"]] for f in findings]
    story.append(make_pdf_table([TH["rule_id"], TH["description"], TH["fingerprint"]],
                                d_rows, [30*mm, 85*mm, CW - 115*mm], ST, C))
    doc.build(story)

# ══════════════════════════════════════════════════════════════════════════════
# DOCX
# ══════════════════════════════════════════════════════════════════════════════

def generate_docx(data: dict, out_path: str) -> None:
    from docx import Document
    from docx.shared import Pt, RGBColor, Cm
    from docx.enum.text import WD_ALIGN_PARAGRAPH

    TW = 17.0
    doc = Document()
    docx_set_default_font(doc, "Arial")
    for sec in doc.sections:
        sec.top_margin = sec.bottom_margin = Cm(2)
        sec.left_margin = sec.right_margin = Cm(2)

    findings = data["findings"]; has_leak = data["total"] > 0

    t = doc.add_heading(TH["title"], 0); t.alignment = WD_ALIGN_PARAGRAPH.CENTER
    for r in t.runs: r.font.color.rgb = RGBColor.from_string("1A5276")

    meta_rows = [[TH["scanned"], data["scanned_at"]]]
    if data.get("repo"):     meta_rows.append([TH["repo"], data["repo"]])
    if data.get("branch"):   meta_rows.append([TH["branch"], data["branch"]])
    if data.get("repo_url"): meta_rows.append([TH["repo_url"], data["repo_url"]])

    docx_make_table(doc, [], meta_rows, [4.5, TW - 4.5])
    doc.add_paragraph()

    gate_hex = "C0392B" if has_leak else "1E8449"
    docx_gate_paragraph(doc, TH["gate_fail"] if has_leak else TH["gate_pass"], gate_hex)
    doc.add_paragraph()

    if not has_leak:
        doc.add_paragraph(TH["no_finding"]); doc.save(out_path); return

    note_p = doc.add_paragraph(TH["note"]); note_p.runs[0].font.size = Pt(8)
    note_p.runs[0].font.color.rgb = RGBColor.from_string("7F8C8D")

    docx_add_heading(doc, TH["summary"])
    docx_make_table(doc, [], [[TH["total"], str(data["total"])]], [4.5, TW - 4.5])
    doc.add_paragraph()

    docx_add_heading(doc, TH["by_sev"], level=2)
    sev_rows = [[sev, str(data["by_sev"].get(sev, 0))] for sev in ["CRITICAL", "HIGH", "MEDIUM", "LOW"] if data["by_sev"].get(sev, 0) > 0]
    t_sum = docx_make_table(doc, [TH["severity"], TH["count"]], sev_rows, [8.0, TW - 8.0])
    for i, row in enumerate(sev_rows):
        docx_color_cell_text(t_sum, i + 1, 0, sev_color(row[0]))
    doc.add_paragraph()

    docx_add_heading(doc, TH["by_rule"], level=2)
    docx_make_table(doc, [TH["rule"], TH["count"]], [[r, str(c)] for r, c in list(data["by_rule"].items())[:15]], [TW - 3.0, 3.0])
    doc.add_paragraph()

    docx_add_heading(doc, TH["by_file"], level=2)
    docx_make_table(doc, [TH["file"], TH["count"]], [[f, str(c)] for f, c in list(data["by_file"].items())[:15]], [TW - 3.0, 3.0])
    doc.add_paragraph()

    doc.add_page_break(); docx_add_heading(doc, TH["findings"])
    note_p2 = doc.add_paragraph(TH["note"]); note_p2.runs[0].font.size = Pt(8)
    note_p2.runs[0].font.color.rgb = RGBColor.from_string("7F8C8D")
    rows = []
    for f in findings:
        ls = str(f["start_line"])
        if f["end_line"] and f["end_line"] != f["start_line"]: ls += f"-{f['end_line']}"
        rows.append([f["severity"], f["rule_id"], f["file"], ls, f["secret"], f["entropy"]])
    t_f = docx_make_table(doc, [TH["severity"], TH["rule_id"], TH["file"], TH["line"], TH["secret"], TH["entropy"]],
                    rows, [2.0, 3.5, 5.0, 1.5, 4.0, TW - 16.0])
    for i, f in enumerate(findings):
        docx_color_cell_text(t_f, i + 1, 0, sev_color(f["severity"]))
    doc.add_paragraph()

    docx_add_heading(doc, TH["add_detail"], level=2)
    docx_make_table(doc, [TH["rule_id"], TH["description"], TH["fingerprint"]],
                    [[f["rule_id"], f["description"][:100] + "…" if len(f["description"]) > 100 else f["description"],
                      f["fingerprint"]] for f in findings], [3.5, 8.5, TW - 12.0])
    doc.save(out_path)

# ══════════════════════════════════════════════════════════════════════════════
# XLSX
# ══════════════════════════════════════════════════════════════════════════════

def generate_xlsx(data: dict, out_path: str) -> None:
    from openpyxl import Workbook
    from openpyxl.styles import Font, PatternFill

    wb = Workbook(); findings = data["findings"]; has_leak = data["total"] > 0
    S  = xlsx_styles()

    ws1 = wb.active; ws1.title = "📊 Summary"
    xlsx_title_row(ws1, TH["title"], S, end_col=4)

    _meta = [(TH["scanned"], data["scanned_at"])]
    if data.get("repo"):     _meta.append((TH["repo"], data["repo"]))
    if data.get("branch"):   _meta.append((TH["branch"], data["branch"]))
    if data.get("repo_url"): _meta.append((TH["repo_url"], data["repo_url"]))

    for i, (k, v) in enumerate(_meta, start=2):
        c1 = ws1.cell(row=i, column=1, value=k); c1.font = S["BBLUE"]; c1.fill = S["LFILL"]; c1.border = S["BDR"]; c1.alignment = S["LFT"]
        ws1.merge_cells(f"B{i}:D{i}"); c2 = ws1.cell(row=i, column=2, value=v); c2.font = S["NRM"]; c2.border = S["BDR"]; c2.alignment = S["LFT"]

    gate_row = 2 + len(_meta) + 1
    gate_col = "C0392B" if has_leak else "1E8449"
    gate_txt = TH["gate_fail"] if has_leak else TH["gate_pass"]
    ws1.merge_cells(f"A{gate_row}:D{gate_row}"); gc = ws1.cell(row=gate_row, column=1, value=gate_txt)
    gc.font = Font(bold=True, color=gate_col, name="Arial", size=11)
    gc.fill = S["LFILL"] if has_leak else S["WFILL"]
    gc.alignment = S["CTR"]; gc.border = S["BDR"]; ws1.row_dimensions[gate_row].height = 22

    row = gate_row + 2; xlsx_section_header(ws1, row, TH["summary"], S, end_col=4); row += 1
    c1 = ws1.cell(row=row, column=1, value=TH["total"])
    c1.font = Font(bold=True, name="Arial", size=10); c1.fill = S["LFILL"]; c1.border = S["BDR"]; c1.alignment = S["LFT"]
    ws1.merge_cells(f"B{row}:D{row}"); c2 = ws1.cell(row=row, column=2, value=data["total"])
    c2.font = Font(bold=True, name="Arial", size=14, color="C0392B")
    c2.fill = S["LFILL"]; c2.border = S["BDR"]; c2.alignment = S["CTR"]; row += 2

    xlsx_section_header(ws1, row, TH["by_sev"], S, end_col=4); row += 1
    xlsx_hcell(ws1, row, 1, TH["severity"], S, 22); xlsx_hcell(ws1, row, 2, TH["count"], S, 14); row += 1
    for i, sev in enumerate(["CRITICAL", "HIGH", "MEDIUM", "LOW"]):
        cnt = data["by_sev"].get(sev, 0)
        if cnt == 0: continue
        alt = i % 2 == 0; sc = sev_color(sev).lstrip("#")
        xlsx_dcell(ws1, row, 1, sev, S, alt, bold=True, color=sc)
        xlsx_dcell(ws1, row, 2, cnt, S, alt); row += 1

    row += 1; xlsx_section_header(ws1, row, TH["by_rule"], S, end_col=4); row += 1
    xlsx_hcell(ws1, row, 1, TH["rule"], S, 30); xlsx_hcell(ws1, row, 2, TH["count"], S, 14); row += 1
    for i, (r_id, cnt) in enumerate(list(data["by_rule"].items())[:15]):
        alt = i % 2 == 0
        xlsx_dcell(ws1, row, 1, r_id, S, alt, align=S["LFT"])
        xlsx_dcell(ws1, row, 2, cnt, S, alt); row += 1

    row += 1; xlsx_section_header(ws1, row, TH["by_file"], S, end_col=4); row += 1
    xlsx_hcell(ws1, row, 1, TH["file"], S, 45); xlsx_hcell(ws1, row, 2, TH["count"], S, 14); row += 1
    for i, (fname, cnt) in enumerate(list(data["by_file"].items())[:15]):
        alt = i % 2 == 0
        xlsx_dcell(ws1, row, 1, fname, S, alt, align=S["LFT"])
        xlsx_dcell(ws1, row, 2, cnt, S, alt); row += 1
    ws1.column_dimensions["A"].width = 28
    ws1.column_dimensions["B"].width = 30
    ws1.column_dimensions["C"].width = 30
    ws1.column_dimensions["D"].width = 30

    ws2 = wb.create_sheet("🔴 Findings")
    xlsx_title_row(ws2, f"{TH['findings']} ({data['total']} items)", S, end_col=6)
    ws2.merge_cells("A2:F2")
    note_c = ws2.cell(row=2, column=1, value=TH["note"])
    note_c.font = Font(name="Arial", size=8, color="7F8C8D"); note_c.alignment = S["LFT"]
    for col, (h, w) in enumerate(zip(
        [TH["severity"], TH["rule_id"], TH["file"], TH["line"], TH["secret"], TH["entropy"]],
        [14, 28, 40, 12, 32, 12]
    ), 1):
        xlsx_hcell(ws2, 3, col, h, S, w)
    if not findings:
        ws2.cell(row=4, column=1, value=TH["no_finding"]).font = S["NRM"]
    else:
        for i, f in enumerate(findings):
            r = i + 4; alt = i % 2 == 0; sc = sev_color(f["severity"]).lstrip("#")
            ls = str(f["start_line"])
            if f["end_line"] and f["end_line"] != f["start_line"]: ls += f"-{f['end_line']}"
            xlsx_dcell(ws2, r, 1, f["severity"],  S, alt, bold=True, color=sc)
            xlsx_dcell(ws2, r, 2, f["rule_id"],   S, alt, align=S["LFT"])
            xlsx_dcell(ws2, r, 3, f["file"],       S, alt, align=S["LFT"])
            xlsx_dcell(ws2, r, 4, ls,              S, alt)
            xlsx_dcell(ws2, r, 5, f["secret"],     S, alt, align=S["LFT"])
            xlsx_dcell(ws2, r, 6, f["entropy"],    S, alt)
            ws2.row_dimensions[r].height = 22

    ws3 = wb.create_sheet("📋 Details")
    xlsx_title_row(ws3, TH["add_detail"], S, end_col=4)
    for col, (h, w) in enumerate(zip(
        [TH["rule_id"], TH["description"], TH["fingerprint"], TH["tags"]],
        [25, 60, 40, 20]
    ), 1):
        xlsx_hcell(ws3, 2, col, h, S, w)
    for i, f in enumerate(findings):
        r = i + 3; alt = i % 2 == 0
        xlsx_dcell(ws3, r, 1, f["rule_id"],     S, alt, align=S["LFT"])
        xlsx_dcell(ws3, r, 2, f["description"], S, alt, align=S["LFT"])
        xlsx_dcell(ws3, r, 3, f["fingerprint"], S, alt, align=S["LFT"])
        xlsx_dcell(ws3, r, 4, f["tags"],        S, alt, align=S["LFT"])
        ws3.row_dimensions[r].height = 28

    wb.save(out_path)

# ══════════════════════════════════════════════════════════════════════════════
# Main
# ══════════════════════════════════════════════════════════════════════════════

def main():
    json_path = sys.argv[1] if len(sys.argv) > 1 else "gitleaks-report.json"
    out_dir   = sys.argv[2] if len(sys.argv) > 2 else os.path.dirname(json_path) or "reports"

    if not os.path.exists(json_path):
        print(f"[ERROR] File not found: {json_path}", file=sys.stderr); sys.exit(1)
    os.makedirs(out_dir, exist_ok=True)

    findings = load_report(json_path)
    data     = parse_report(findings)
    
    data["repo"]     = os.environ.get("REPO_PATH", "-")
    data["branch"]   = os.environ.get("BRANCH_NAME", "-")
    data["repo_url"] = os.environ.get("REPO_URL", "-")

    project_name = os.environ.get("PROJECT_NAME", "")
    deploy_env   = os.environ.get("DEPLOY_ENV", "")
    date = datetime.now().strftime("%Y%m%d")

    if project_name and deploy_env:
        base = f"gitleaks-{project_name}-{deploy_env}-{date}"
    else:
        base = f"gitleaks-report_{date}"
    print(f"[INFO] Gitleaks: {data['total']} secrets found (repo={data['repo']} branch={data['branch']})")
    generate_pdf (data, os.path.join(out_dir, f"{base}.pdf"))
    generate_docx(data, os.path.join(out_dir, f"{base}.docx"))
    generate_xlsx(data, os.path.join(out_dir, f"{base}.xlsx"))

if __name__ == "__main__":
    main()