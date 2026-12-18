#!/usr/bin/env python3
"""Map manual/automated test cases to the exact code they exercise, without an LLM.

Inputs   tracer/testcases/*.feature   Gherkin (tags: @junit:Class#method, @entry:<entry id>)
         tracer/testcases/*.csv       Jira/Xray/TestRail/Zephyr style exports (one row per step)
         --junit Class#method         automated tests given on the command line
Config   tracer/step-rules.json       step text regex -> entry points, plus dynamic-dispatch hints
Graph    tracer/build/callgraph.json  from StaticCallGraph.java
Runtime  tracer/build/runtime/*.json  from RuntimeTracer.java (--runtime runs it for linked tests)
Output   tracer/build/report.html and report.json
"""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import html
import json
import re
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
BUILD = HERE / "build"

HTTP_IN_TEXT = re.compile(r"\b(GET|POST|PUT|DELETE|PATCH)\s+(/[^\s\"'`,;)]*)", re.I)
EXPLICIT_ENTRY = re.compile(r"\[entry:\s*([^\]]+)\]", re.I)

CSV_COLUMNS = {
    "key": ["test key", "issue key", "key", "id", "test case id", "tc id", "case id"],
    "title": ["summary", "title", "test case", "name", "test name"],
    "step": ["step", "action", "test step", "steps", "step action", "step description"],
    "data": ["data", "test data", "step data"],
    "expected": ["expected result", "expected", "expected results", "expected outcome"],
    "junit": ["junit", "automated test", "automation", "automated by"],
    "labels": ["labels", "tags"],
}


# ---------------------------------------------------------------------------------------------
# Test case parsing
# ---------------------------------------------------------------------------------------------

def new_case(case_id, title, source, tags):
    return {"id": case_id, "title": title, "source": source, "tags": list(tags), "junit": [], "entries": [], "steps": []}


def apply_tags(case, tags):
    for tag in tags:
        if tag.startswith("@junit:"):
            case["junit"].append(tag[len("@junit:"):])
        elif tag.startswith("@entry:"):
            case["entries"].append(tag[len("@entry:"):].replace("_", " "))
        elif re.fullmatch(r"@[A-Z][A-Z0-9]+-\d+", tag):
            case["id"] = tag[1:]


def parse_feature(path: Path):
    cases, feature_tags, pending, background, current, feature = [], [], [], [], None, path.stem
    in_background = False
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("|") or line.startswith('"""'):
            continue
        if line.startswith("@"):
            pending += line.split()
            continue
        head, _, rest = line.partition(":")
        head = head.strip().lower()
        if head == "feature":
            feature, feature_tags, pending = rest.strip(), pending, []
        elif head == "background":
            in_background, pending = True, []
        elif head in ("scenario", "scenario outline", "example", "scenario template"):
            in_background = False
            current = new_case(f"{path.stem}-{len(cases) + 1}", rest.strip(), f"{path.name} ({feature})", feature_tags + pending)
            apply_tags(current, feature_tags + pending)
            current["steps"] = [dict(s) for s in background]
            cases.append(current)
            pending = []
        elif head == "examples":
            continue
        else:
            m = re.match(r"(Given|When|Then|And|But|\*)\s+(.*)", line)
            if not m:
                continue
            step = {"keyword": m.group(1), "text": m.group(2), "data": "", "expected": ""}
            if in_background:
                background.append(step)
            elif current is not None:
                current["steps"].append(step)
    return cases


def parse_csv(path: Path):
    with path.open(encoding="utf-8-sig", newline="") as fh:
        reader = csv.DictReader(fh)
        lower = {h.lower().strip(): h for h in (reader.fieldnames or [])}
        col = {k: next((lower[c] for c in cands if c in lower), None) for k, cands in CSV_COLUMNS.items()}
        cases, current = [], None
        for row in reader:
            get = lambda k: (row.get(col[k]) or "").strip() if col[k] else ""
            key = get("key")
            if key and (current is None or current["id"] != key):
                current = new_case(key, get("title") or key, path.name, [])
                cases.append(current)
            elif current is None:
                current = new_case(f"{path.stem}-1", get("title") or path.stem, path.name, [])
                cases.append(current)
            for ref in re.split(r"[\s,;]+", get("junit")):
                if ref and ref not in current["junit"]:
                    current["junit"].append(ref)
            labels = [t if t.startswith("@") else "@" + t for t in re.split(r"[\s,;]+", get("labels")) if t]
            apply_tags(current, labels)
            current["tags"] += labels
            if get("step"):
                current["steps"].append({"keyword": f"Step {len(current['steps']) + 1}", "text": get("step"),
                                         "data": get("data"), "expected": get("expected")})
    return cases


# ---------------------------------------------------------------------------------------------
# Graph helpers
# ---------------------------------------------------------------------------------------------

class Graph:
    def __init__(self, doc):
        self.nodes = doc["nodes"]
        self.edges = doc["edges"]
        self.prod_entries, self.junit_entries = {}, {}
        for e in doc["entries"]:
            if e["kind"] == "junit":
                self.junit_entries[e["id"][len("junit:"):]] = e
            elif not e.get("test"):
                self.prod_entries.setdefault(e["id"], e)
        self.tools = sorted(e["label"] for e in self.prod_entries.values() if e["kind"] == "tool")
        self.lambdas = defaultdict(list)
        for nid, n in self.nodes.items():
            if n["kind"] == "lambda":
                owner = self.nodes.get(n.get("owner", ""), {})
                self.lambdas[(n["cls"], owner.get("method", ""))].append((n["line"], nid))
        for v in self.lambdas.values():
            v.sort()

    def label(self, nid):
        n = self.nodes.get(nid)
        if nid.startswith("ext:"):
            return nid[4:].replace("#", ".")
        if not n:
            return nid
        cls = n["cls"].rsplit(".", 1)[-1]
        if n["kind"] == "lambda":
            return f"{cls}.{n['method'].split(' ')[0]} → lambda at line {n['line']}"
        if n["kind"] == "ctor":
            return f"new {cls}{n.get('sig', '()')}"
        return f"{cls}.{n['method']}{n.get('sig', '()')}"

    def where(self, nid):
        n = self.nodes.get(nid, {})
        return f"{n['file']}:{n['line']}" if n.get("file") else ""

    def resolve_junit(self, ref):
        if ref in self.junit_entries:
            return ref
        hits = [k for k in self.junit_entries if k.endswith("." + ref) or k.endswith(ref)]
        return hits[0] if len(hits) == 1 else None

    def runtime_to_static(self, rid):
        """Runtime lambda ids carry javac's lambda$enclosing$N name and first line; pick the static lambda."""
        m = re.match(r"(.+)#lambda\$(.+)\$\d+@L(\d+)$", rid)
        if not m:
            return rid if rid in self.nodes else None
        cls, enclosing, line = m.group(1), m.group(2), int(m.group(3))
        enclosing = {"new": "<init>", "static": "<field initializers>"}.get(enclosing, enclosing)
        best = None
        for l, nid in self.lambdas.get((cls, enclosing), []):
            if l <= line:
                best = nid
        return best


def match_http(graph, verb, path):
    path = path.split("?")[0].rstrip("/") or "/"
    segs = path.strip("/").split("/")
    exact, templ = [], []
    for eid, e in graph.prod_entries.items():
        if e["kind"] != "http":
            continue
        ev, _, ep = e["label"].partition(" ")
        if ev.upper() not in (verb.upper(), "ANY", "*"):
            continue
        if ep == path:
            exact.append(eid)
            continue
        esegs = ep.strip("/").split("/")
        if len(esegs) == len(segs) and all(a == b or a.startswith("{") or b.startswith("{") for a, b in zip(esegs, segs)):
            templ.append(eid)
    return exact or templ


def map_step(graph, rules, text):
    """Returns [(entry id, how)] for one step. Order: explicit tag, HTTP verb+path, tool name, rules."""
    found = []
    for m in EXPLICIT_ENTRY.finditer(text):
        found += [(x.strip(), "explicit [entry:]") for x in m.group(1).split(",")]
    for m in HTTP_IN_TEXT.finditer(text):
        found += [(eid, f"HTTP '{m.group(1).upper()} {m.group(2)}' in step") for eid in match_http(graph, m.group(1), m.group(2))]
    for tool in graph.tools:
        if re.search(rf"(?<![\w-]){re.escape(tool)}(?![\w-])", text):
            found.append((f"tool:{tool}", f"tool name '{tool}' in step"))
    for rule in rules.get("rules", []):
        if re.search(rule["pattern"], text, re.I):
            found += [(eid, f"rule /{rule['pattern']}/") for eid in rule["entries"]]
    seen, out = set(), []
    for eid, how in found:
        if eid not in seen:
            seen.add(eid)
            out.append((eid, how))
    return out


def entry_roots(graph, eid):
    """Entry id -> (label, [node ids]). Supports http:/tool:/scheduled:/message:/main:, junit:, node:<regex>."""
    if eid.startswith("node:"):
        pat = re.compile(eid[5:])
        hits = [n for n in graph.nodes if pat.search(n) and ("$lambda" not in n or "lambda" in eid)]
        return (", ".join(graph.label(n) for n in hits) or eid[5:]), hits
    if eid.startswith("junit:"):
        ref = graph.resolve_junit(eid[6:])
        e = graph.junit_entries.get(ref)
        return (f"JUnit {ref}", e["targets"]) if e else (eid, [])
    e = graph.prod_entries.get(eid)
    return (e["label"], e["targets"]) if e else (eid, [])


# ---------------------------------------------------------------------------------------------
# Static call tree
# ---------------------------------------------------------------------------------------------

class Walker:
    def __init__(self, graph, rules, depth, include_tests):
        self.g, self.rules, self.depth, self.include_tests = graph, rules, depth, include_tests
        self.hints = [(re.compile(h["from"]), h["to"], h.get("note", "")) for h in rules.get("dispatch", [])]

    def children(self, nid):
        out = []
        for e in self.g.edges.get(nid, []):
            to = e["to"]
            if not self.include_tests and self.g.nodes.get(to, {}).get("test"):
                continue
            out.append((to, e["kind"], e["line"]))
        for pat, targets, note in self.hints:
            if pat.search(nid):
                for t in targets:
                    if ":" in t.split("#")[0] and not t.startswith("node:"):
                        out.append(("ref:" + t, "dynamic", 0))
                    else:
                        rx = re.compile(t[5:] if t.startswith("node:") else t)
                        out += [(n, "dynamic", 0) for n in self.g.nodes if rx.search(n)]
        out.sort(key=lambda x: (x[2] == 0, x[2]))
        return out

    def tree(self, root):
        shown = set()

        def walk(nid, kind, line, depth, path):
            node = {"id": nid, "kind": kind, "line": line, "children": []}
            if nid.startswith("ref:"):
                node["note"] = "dynamic dispatch, see entry"
                return node
            if nid in path:
                node["note"] = "recursive call"
                return node
            if nid in shown:
                node["note"] = "expanded above"
                return node
            shown.add(nid)
            kids = self.children(nid)
            if depth >= self.depth and kids:
                node["note"] = "depth limit"
                return node
            for to, k, l in kids:
                node["children"].append(walk(to, k, l, depth + 1, path | {nid}))
            return node

        return walk(root, "entry", 0, 0, frozenset())

    def reachable(self, roots):
        seen, stack = set(), list(roots)
        while stack:
            nid = stack.pop()
            if nid in seen or nid.startswith("ref:"):
                continue
            seen.add(nid)
            stack += [to for to, _, _ in self.children(nid)]
        return seen


# ---------------------------------------------------------------------------------------------
# Runtime
# ---------------------------------------------------------------------------------------------

def runtime_file(selector):
    return BUILD / "runtime" / (re.sub(r"[^A-Za-z0-9_.#-]", "_", selector) + ".json")


def run_runtime(selectors, rerun):
    todo = [s for s in selectors if rerun or not runtime_file(s).exists()]
    cp = BUILD / "runtime-cp.txt"
    if not todo:
        return
    if not cp.exists():
        sys.exit(f"missing {cp}; run tracer/run.ps1 once to build it")
    cmd = ["java", str(HERE / "RuntimeTracer.java"), str(cp), str(BUILD / "runtime"), "com.agent.app.", *todo]
    print("tracing", len(todo), "test(s) at runtime ...")
    subprocess.run(cmd, check=False)


def load_runtime(graph, selector):
    f = runtime_file(selector)
    if not f.exists():
        return None
    doc = json.loads(f.read_text(encoding="utf-8"))
    executed = {}
    for rid, count in doc["executed"].items():
        sid = graph.runtime_to_static(rid) or rid
        executed[sid] = executed.get(sid, 0) + count
    doc["executed_static"] = executed
    return doc


def runtime_under_roots(graph, doc, roots):
    """Production methods that production code called inside a step entry point (test stubs and class init excluded)."""
    found = set()

    def walk(frame, inside, caller_is_test):
        sid = graph.runtime_to_static(frame["m"]) or frame["m"]
        node = graph.nodes.get(sid, {})
        inside = inside or sid in roots
        if inside and not caller_is_test and node.get("kind") != "init":
            found.add(sid)
        for c in frame.get("c", []):
            walk(c, inside, bool(node.get("test")))

    for t in doc["threads"]:
        for c in t["calls"]:
            walk(c, False, True)
    return found


# ---------------------------------------------------------------------------------------------
# Report
# ---------------------------------------------------------------------------------------------

def esc(s):
    return html.escape(str(s), quote=True)


def anchor(s):
    return re.sub(r"[^A-Za-z0-9]+", "-", s).strip("-")


KIND_TEXT = {"call": "", "new": "new", "ref": "method ref", "lambda": "defines lambda", "anon": "anonymous class",
             "dispatch": "may dispatch to", "dynamic": "dynamic", "entry": "entry"}


def render_tree(graph, node, executed, open_depth=2, depth=0):
    nid = node["id"]
    kind = KIND_TEXT.get(node["kind"], node["kind"])
    if nid.startswith("ref:"):
        target = nid[4:]
        if target.endswith("*"):
            prefix = target[:-1]
            links = ", ".join(f'<a href="#entry-{anchor(e)}">{esc(e)}</a>' for e in graph.prod_entries if e.startswith(prefix))
            return f'<li class="leaf dyn"><span class="k">dynamic</span> any of: {links}</li>'
        return f'<li class="leaf dyn"><span class="k">dynamic</span> <a href="#entry-{anchor(target)}">{esc(target)}</a></li>'
    ext = nid.startswith("ext:")
    badge = ""
    if executed is not None and not ext:
        badge = '<span class="ok" title="executed by the linked JUnit test">ran</span>' if nid in executed \
            else '<span class="no" title="not executed by the linked JUnit test">not run</span>'
    where = graph.where(nid)
    callsite = f' <span class="cs">called at line {node["line"]}</span>' if node["line"] else ""
    note = f' <span class="note">{esc(node["note"])}</span>' if node.get("note") else ""
    cls = "ext" if ext else graph.nodes.get(nid, {}).get("kind", "")
    head = (f'<span class="k">{esc(kind)}</span> <code class="{cls}">{esc(graph.label(nid))}</code> {badge}'
            f'<span class="loc">{esc(where)}</span>{callsite}{note}')
    if not node["children"]:
        return f'<li class="leaf" data-id="{esc(nid)}">{head}</li>'
    inner = "".join(render_tree(graph, c, executed, open_depth, depth + 1) for c in node["children"])
    op = " open" if depth < open_depth else ""
    return f'<li data-id="{esc(nid)}"><details{op}><summary>{head}</summary><ul>{inner}</ul></details></li>'


def render_runtime_frame(graph, f, depth=0):
    sid = graph.runtime_to_static(f["m"]) or f["m"]
    label = graph.label(sid) if sid in graph.nodes else f["m"]
    where = graph.where(sid)
    count = f' <span class="cnt">×{f["n"]}</span>' if f.get("n", 1) != 1 else ""
    callsite = f' <span class="cs">called at line {f["line"]}</span>' if f.get("line") else ""
    test = " t" if graph.nodes.get(sid, {}).get("test") else ""
    head = f'<code class="{test}">{esc(label)}</code>{count} <span class="loc">{esc(where)}</span>{callsite}'
    if not f.get("c"):
        return f"<li class=\"leaf\">{head}</li>"
    op = " open" if depth < 3 else ""
    inner = "".join(render_runtime_frame(graph, c, depth + 1) for c in f["c"])
    return f"<li><details{op}><summary>{head}</summary><ul>{inner}</ul></details></li>"


CSS = """
body{font:14px/1.45 -apple-system,Segoe UI,Roboto,sans-serif;margin:0;color:#1d2330;background:#f6f7f9}
header{background:#1d2330;color:#fff;padding:16px 28px}header h1{margin:0;font-size:20px}
header .sub{color:#aab3c5;font-size:13px}main{padding:20px 28px;max-width:1400px}
section.case{background:#fff;border:1px solid #dde1e8;border-radius:8px;margin:18px 0;padding:14px 18px}
h2{font-size:17px;margin:4px 0 8px}h3{font-size:15px;margin:16px 0 6px}
table{border-collapse:collapse;width:100%;font-size:13px}td,th{border-bottom:1px solid #eceef2;padding:4px 8px;text-align:left;vertical-align:top}
th{background:#f0f2f5}.step{border-left:3px solid #5b7cfa;padding:4px 10px;margin:10px 0;background:#fafbff}
.step.unmapped{border-color:#e8a33d;background:#fff8ec}.kw{font-weight:600;color:#5b7cfa}.exp{color:#555;font-size:13px}
ul{list-style:none;padding-left:18px;margin:2px 0}li{margin:1px 0}summary{cursor:pointer}
.leaf{padding-left:14px}code{font:12.5px Consolas,monospace;background:#f0f2f6;padding:0 4px;border-radius:3px}
code.ext{background:#fde9e9;color:#9b2c2c}code.lambda{background:#efe9fd}code.abstract{background:#fff3cd}code.t{background:#e6f4ea}
.k{color:#7a8396;font-size:11.5px;text-transform:uppercase;letter-spacing:.03em;margin-right:4px}
.loc{color:#7a8396;font-size:12px;margin-left:6px}.cs{color:#a0a7b4;font-size:11.5px}
.note{background:#eef0f4;color:#556;font-size:11px;padding:0 5px;border-radius:8px;margin-left:4px}
.ok{background:#d8f3dc;color:#1b6b33;font-size:11px;padding:0 6px;border-radius:8px}
.no{background:#eceef2;color:#888;font-size:11px;padding:0 6px;border-radius:8px}
.cnt{color:#b05d00;font-size:12px}.dyn a{font-size:12.5px}.how{color:#7a8396;font-size:12px}
.warn{color:#a35b00}.pass{color:#1b6b33;font-weight:600}.fail{color:#b42318;font-weight:600}
.tools{position:sticky;top:0;background:#f6f7f9;padding:8px 0;z-index:2}.tools input{width:320px;padding:4px 8px}
.hidden{display:none}.legend span{margin-right:12px}
"""

JS = """
function setAll(open){document.querySelectorAll('details').forEach(d=>d.open=open)}
function filterTree(q){q=q.toLowerCase();document.querySelectorAll('li[data-id]').forEach(li=>{
 const hit=!q||li.dataset.id.toLowerCase().includes(q)||li.innerText.toLowerCase().includes(q);
 li.classList.toggle('hidden',!hit);if(q&&hit){let p=li.parentElement;while(p){if(p.tagName==='DETAILS')p.open=true;p=p.parentElement}}})}
"""


def build_report(graph, walker, cases, depth):
    out_cases, parts = [], []
    toc = []
    for case in cases:
        runtimes = []
        for ref in case["junit"]:
            sel = graph.resolve_junit(ref) or ref
            runtimes.append((sel, load_runtime(graph, sel)))
        executed = None
        if any(r for _, r in runtimes):
            executed = {}
            for _, r in runtimes:
                if r:
                    for k, v in r["executed_static"].items():
                        executed[k] = executed.get(k, 0) + v

        rules = walker.rules
        steps_out, all_roots, junit_roots, step_html = [], [], [], []
        steps = list(case["steps"])
        for eid in case["entries"]:
            steps.insert(0, {"keyword": "Entry", "text": f"[entry: {eid}]", "data": "", "expected": ""})
        for ref in case["junit"]:
            sel = graph.resolve_junit(ref) or ref
            steps.append({"keyword": "JUnit", "text": f"[entry: junit:{sel}]", "data": "", "expected": "automated test linked to this case"})

        for step in steps:
            text = " ".join(x for x in (step["text"], step["data"]) if x)
            mapped = map_step(graph, rules, text)
            entries_out, trees_html = [], []
            for eid, how in mapped:
                label, roots = entry_roots(graph, eid)
                is_junit = eid.startswith("junit:")
                w = Walker(graph, rules, depth, include_tests=is_junit)
                (junit_roots if is_junit else all_roots).extend(roots)
                methods = sorted(w.reachable(roots))
                entries_out.append({"entry": eid, "label": label, "matchedBy": how, "roots": roots,
                                    "methods": [{"id": m, "where": graph.where(m)} for m in methods]})
                if not roots:
                    trees_html.append(f'<div class="warn">Entry <code>{esc(eid)}</code> not found in the call graph.</div>')
                    continue
                trees = "".join(render_tree(graph, w.tree(r), executed) for r in roots)
                trees_html.append(f'<div><b>{esc(label)}</b> <span class="how">matched by {esc(how)}, '
                                  f'{len(methods)} reachable methods</span><ul>{trees}</ul></div>')
            steps_out.append({"keyword": step["keyword"], "text": step["text"], "data": step["data"],
                              "expected": step["expected"], "entries": entries_out})
            cls = "step" if mapped else "step unmapped"
            body = "".join(trees_html) if mapped else (
                '<div class="warn">No entry point matched. Add a rule to <code>tracer/step-rules.json</code>, '
                'an HTTP verb and path, a tool name, or an <code>[entry: ...]</code> tag to this step.</div>')
            exp = f'<div class="exp">Expected: {esc(step["expected"])}</div>' if step["expected"] else ""
            data = f' <span class="exp">Data: {esc(step["data"])}</span>' if step["data"] else ""
            step_html.append(f'<div class="{cls}"><span class="kw">{esc(step["keyword"])}</span> {esc(step["text"])}{data}{exp}{body}</div>')

        if all_roots:
            reach = walker.reachable(all_roots)
        else:
            reach = {n for n in Walker(graph, rules, depth, True).reachable(junit_roots) if not graph.nodes.get(n, {}).get("test")}
        prod = sorted(n for n in reach if not n.startswith("ext:"))
        exts = sorted(n for n in reach if n.startswith("ext:"))
        rows = []
        for n in prod:
            status = "" if executed is None else ('<span class="ok">ran</span>' if n in executed else '<span class="no">not run</span>')
            rows.append(f"<tr><td><code>{esc(graph.label(n))}</code></td><td>{esc(graph.where(n))}</td><td>{status}</td></tr>")
        ext_html = ", ".join(f"<code class=ext>{esc(graph.label(e))}</code>" for e in exts) or "none"

        runtime_html = []
        cov = {}
        for sel, r in runtimes:
            if not r:
                runtime_html.append(f'<p class="warn">No runtime trace for <code>{esc(sel)}</code> yet. Run with <code>--runtime</code>.</p>')
                continue
            status = '<span class="pass">PASSED</span>' if r["passed"] else f'<span class="fail">FAILED (exit {r["exitCode"]})</span>'
            ex = {k for k in r["executed_static"] if not graph.nodes.get(k, {}).get("test")}
            confirmed = sorted(set(prod) & ex)
            under = runtime_under_roots(graph, r, set(all_roots))
            gaps = sorted(n for n in under - set(prod) if n in graph.nodes and not graph.nodes[n].get("test"))
            other = sorted(n for n in ex - set(prod) - set(gaps) if n in graph.nodes)
            cov[sel] = {"passed": r["passed"], "confirmed": len(confirmed), "predicted": len(prod),
                        "ranUnderStepsNotPredicted": gaps, "otherCodeTheTestRan": other}
            threads = "".join(
                f'<h4>Thread <code>{esc(t["thread"])}</code></h4><ul>{"".join(render_runtime_frame(graph, c) for c in t["calls"])}</ul>'
                for t in r["threads"])
            li = lambda ns: "".join(f"<li><code>{esc(graph.label(n))}</code> <span class=loc>{esc(graph.where(n))}</span></li>" for n in ns)
            not_run = len(prod) - len(confirmed)
            runtime_html.append(
                f'<h3>Runtime trace: <code>{esc(sel)}</code> {status} <span class="how">{r["millis"]} ms</span></h3>'
                f'<p>{len(confirmed)} of {len(prod)} statically reachable methods ran; the other {not_run} are paths this test '
                f'does not exercise (other branches, error paths, or code the test replaces with a stub). '
                f'{len(gaps)} methods ran beneath the step entry points without being predicted'
                f'{" (a missing dispatch hint or reflection)" if gaps else ""}.'
                f'{" Trace truncated." if r.get("truncated") else ""}</p>'
                f'{f"<details open><summary class=warn>Ran beneath the steps but not predicted ({len(gaps)})</summary><ul>{li(gaps)}</ul></details>" if gaps else ""}'
                f'<details><summary>Other production code the test ran: setup, routing, calls outside the steps ({len(other)})</summary><ul>{li(other)}</ul></details>'
                f'<details><summary>Call tree as executed</summary>{threads}</details>')

        aid = "case-" + anchor(case["id"])
        unmapped = sum(1 for s in steps_out if not s["entries"])
        runtime_cell = ", ".join(f'{"PASSED" if c["passed"] else "FAILED"} {c["confirmed"]}/{c["predicted"]}'
                                 for c in cov.values()) or "-"
        unmapped_cell = f'<span class="warn">{unmapped}</span>' if unmapped else "0"
        toc.append(f'<tr><td><a href="#{aid}">{esc(case["id"])}</a></td><td>{esc(case["title"])}</td><td>{esc(case["source"])}</td>'
                   f'<td>{len(steps_out)}</td><td>{unmapped_cell}</td><td>{len(prod)}</td><td>{runtime_cell}</td></tr>')
        tags = " ".join(f"<code>{esc(t)}</code>" for t in case["tags"])
        parts.append(
            f'<section class="case" id="{aid}"><h2>{esc(case["id"])}: {esc(case["title"])}</h2>'
            f'<div class="how">{esc(case["source"])} {tags}</div>'
            f'<h3>Steps and call trees</h3>{"".join(step_html)}'
            f'<h3>Classes and methods this case can reach ({len(prod)})</h3>'
            f'<details><summary>Show table</summary><table><tr><th>Method</th><th>Source</th><th>Runtime</th></tr>{"".join(rows)}</table></details>'
            f'<p><b>Leaves the process through:</b> {ext_html}</p>'
            f'{"".join(runtime_html)}</section>')
        out_cases.append({**case, "steps": steps_out, "reachable": prod, "boundaries": exts, "runtime": cov})

    catalog = []
    for eid, e in sorted(graph.prod_entries.items()):
        trees = "".join(render_tree(graph, walker.tree(r), None, open_depth=0) for r in e["targets"])
        catalog.append(f'<div id="entry-{anchor(eid)}" class="step"><b>{esc(eid)}</b> <span class="loc">registered at {esc(e["file"])}:{e["line"]}</span><ul>{trees}</ul></div>')

    stamp = dt.datetime.now().strftime("%Y-%m-%d %H:%M")
    page = f"""<!doctype html><html><head><meta charset="utf-8"><title>Test case call trace</title><style>{CSS}</style><script>{JS}</script></head>
<body><header><h1>Test case call trace</h1><div class="sub">{esc(str(ROOT))} · generated {stamp} · {len(graph.nodes)} methods, {len(graph.prod_entries)} entry points · no LLM involved: javac call resolution + JDI runtime trace</div></header>
<main><div class="tools"><button onclick="setAll(true)">Expand all</button> <button onclick="setAll(false)">Collapse all</button>
<input placeholder="Filter by class or method, e.g. FileRunStore" oninput="filterTree(this.value)">
<span class="legend"><span><code>method</code></span><span><code class="lambda">lambda</code></span><span><code class="abstract">interface</code> (dispatch below)</span><span><code class="ext">I/O boundary</code></span><span><code class="t">test code</code></span><span class="ok">ran</span> <span class="no">not run</span></span></div>
<h2>Test cases</h2><table><tr><th>Case</th><th>Title</th><th>Source</th><th>Steps</th><th>Unmapped</th><th>Reachable methods</th><th>Runtime (ran / predicted)</th></tr>{"".join(toc)}</table>
{"".join(parts)}
<section class="case"><h2>Entry point catalog</h2><p class="how">Every production entry point found in the code. Steps link here for dynamic dispatch (e.g. the model choosing a tool).</p>{"".join(catalog)}</section>
</main></body></html>"""
    return page, out_cases


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("inputs", nargs="*", help="test case files (.feature/.csv); default tracer/testcases/*")
    ap.add_argument("--junit", action="append", default=[], help="Class#method to include as its own case")
    ap.add_argument("--runtime", action="store_true", help="run linked JUnit tests under the runtime tracer")
    ap.add_argument("--rerun", action="store_true", help="re-trace tests even if a runtime trace exists")
    ap.add_argument("--depth", type=int, default=12)
    ap.add_argument("--graph", default=str(BUILD / "callgraph.json"))
    ap.add_argument("--rules", default=str(HERE / "step-rules.json"))
    ap.add_argument("--out", default=str(BUILD / "report.html"))
    args = ap.parse_args()

    graph = Graph(json.loads(Path(args.graph).read_text(encoding="utf-8")))
    rules = json.loads(Path(args.rules).read_text(encoding="utf-8")) if Path(args.rules).exists() else {}
    walker = Walker(graph, rules, args.depth, include_tests=False)

    files = [Path(p) for p in args.inputs] or sorted((HERE / "testcases").glob("*"))
    cases = []
    for f in files:
        if f.suffix == ".feature":
            cases += parse_feature(f)
        elif f.suffix == ".csv":
            cases += parse_csv(f)
    for ref in args.junit:
        c = new_case(ref.rsplit(".", 1)[-1], f"JUnit {ref}", "command line", [])
        c["junit"].append(ref)
        cases.append(c)

    for c in cases:
        for ref in c["junit"]:
            if not graph.resolve_junit(ref):
                print(f"warning: {c['id']}: JUnit test '{ref}' not found (use Class#method)", file=sys.stderr)

    if args.runtime:
        sels = sorted({graph.resolve_junit(r) for c in cases for r in c["junit"]} - {None})
        run_runtime(sels, args.rerun)

    page, out_cases = build_report(graph, walker, cases, args.depth)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(page, encoding="utf-8")
    out.with_suffix(".json").write_text(json.dumps(out_cases, indent=1), encoding="utf-8")
    unmapped = sum(1 for c in out_cases for s in c["steps"] if not s["entries"])
    print(f"report: {len(out_cases)} cases, {sum(len(c['steps']) for c in out_cases)} steps "
          f"({unmapped} unmapped) -> {out}")


if __name__ == "__main__":
    main()
