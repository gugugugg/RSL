"""Independently evaluate the exported NAND networks for arithmetic and tuple handling."""
import csv
from itertools import product
import json
from pathlib import Path
import sys

def evaluate(nodes, feed):
    values = {}
    for node in nodes:
        op = node["op"]
        if op == "constant":
            value = int(node["name"])
        elif op == "input":
            value = feed[node["name"]]
        elif op == "nand":
            first, second = node["in"]
            value = 1 - (values[first] & values[second])
        else:
            raise ValueError(op)
        values[node["id"]] = value
    return values


def verify_tuples(cases):
    direct = ("plainpair", "typedpair", "aliaspair")
    both = ("pairInline", "pairNested", "pairRebuild")
    for group in (direct, both):
        for name in group[1:]:
            for key in ("nodes", "outputs"):
                if cases[group[0]][key] != cases[name][key]:
                    raise ValueError((group[0], name, key))
    for name in ("pairWidth", "pairWrong"):
        reply = cases[name]["reply"]
        if reply["status"] != "ERROR" or "TYPE_MISMATCH" not in reply["diagnostics"][0]["message"]:
            raise ValueError((name, reply))
    out = csv.writer(sys.stdout, lineterminator="\n")
    out.writerow(["case", "word", "gate", "result", "expected", "overflow", "expected_overflow"])
    variants = direct + both + ("pairMux", "pairSelect", "pairSelectRev", "pairStatic", "pairMixed")
    for name, word, gate in product(variants, range(8), range(2)):
        circuit = cases[name]
        pins = circuit["outputs"]
        inputs = {"gate":gate, **{f"word[{i}]":word>>i&1 for i in range(3)}}
        values = evaluate(circuit["nodes"], inputs)
        result = sum(values[pins[f"result[{i}]"]] << i for i in range(3))
        total = word + 1
        if name == "pairMux":
            total = word + (1 if gate else 3)
        elif name == "pairSelect":
            total = total if gate else 0
        elif name == "pairSelectRev":
            total = 0 if gate else total
        elif name == "pairStatic":
            total = 8 if gate else total
        elif name == "pairMixed":
            total &= 7 if gate else 8
        carry = "" if name in direct else values[pins["overflow"]]
        expected_carry = "" if name in direct else total // 8
        out.writerow([name, word, gate, result, total%8, carry, expected_carry])
        if result != total%8 or carry != expected_carry:
            raise ValueError((name, word, gate, result, carry, total))


if sys.argv[1:2] == ["--tuples"]:
    path = Path(sys.argv[2]) if len(sys.argv)>2 else Path(__file__).parent / "raw/tuples.json"
    verify_tuples(json.loads(path.read_text(encoding="utf-8"))["cases"])
    sys.exit(0)

path = Path(sys.argv[1]) if len(sys.argv)>1 else Path(__file__).parent / "raw/adder-logic.json"
logic = json.loads(path.read_text(encoding="utf-8"))
net = next(item for item in logic["networks"] if item.get("kind") == "combinational")
fields = ["wide", "modular", "limited", "carry", "low", "product", "backward", "selected"]
widths = [4, 3, 3, 1, 3, 5, 3, 3]
pins = {name if width==1 else f"{name}[{i}]" for name,width in zip(fields,widths) for i in range(width)}
if {item["name"] for item in net["outputs"]} != pins or len(net["outputs"]) != len(pins):
    raise ValueError("输出位缺失或重复")
inputs = [item for item in net["nodes"] if item["op"] == "input"]
ids = {n["name"]:n["id"] for n in inputs}
outputs = {port["name"]:port["node"] for port in net["outputs"]}
zero = next(n["id"] for n in net["nodes"] if n["op"] == "constant" and int(n["name"]) == 0)
if len(net.get("selectors", [])) != 3:
    raise ValueError("需要三个逐位选择器")
for bit,selector in enumerate(net["selectors"]):
    right = ids[f"right[{bit}]"] if bit<2 else zero
    actual = selector["condition"], selector["whenTrue"], selector["whenFalse"], selector["result"]
    expected = ids["choose"], ids[f"left[{bit}]"], right, outputs[f"selected[{bit}]"]
    if actual != expected:
        raise ValueError(f"选择器第 {bit} 位的输入或输出映射有误")

out = csv.writer(sys.stdout,lineterminator="\n")
out.writerow(["left","right","choose", *fields, *["expected_"+name for name in fields]])
for a,b,choose in product(range(8),range(4),[0,1]):
    feed = {"choose":choose, **{f"left[{i}]":a>>i&1 for i in range(3)}, **{f"right[{i}]":b>>i&1 for i in range(2)}}
    values = evaluate(net["nodes"], feed)
    actual = dict.fromkeys(fields,0)
    for port in net["outputs"]:
        name,_,suffix = port["name"].partition("[")
        actual[name] |= values[port["node"]] << int(suffix[:-1] or "0")
    got = list(actual.values())
    expected = [a+b, (a+b)%8, min(7,a+b), int(a+b>=8), (a+b)%8, a*b, int(f"{a:03b}"[::-1],2), a if choose else b]
    out.writerow([a,b,choose, *got, *expected])
    if got!=expected:
        raise ValueError((a,b,choose,got,expected))
