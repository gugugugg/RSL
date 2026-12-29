"""Optional cross-check from the project root using an installed Python MCP SDK."""

import asyncio
import json
import os
from importlib.metadata import version
from pathlib import Path

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client


async def main():
    launcher = Path("rsl.bat").resolve(strict=True)
    env = {k: os.environ[k] for k in ("JAVA_HOME", "ProgramFiles") if k in os.environ}
    server = StdioServerParameters(command=str(launcher), args=["mcp"], env=env)
    rows = []
    async with stdio_client(server) as (reader, writer):
        async with ClientSession(reader, writer) as client:
            hello = await client.initialize()
            tools = await client.list_tools()
            for case in ("twin", "tamper", "repair"):
                folder = Path("evidence/02") / case
                bp, report = str(folder / "candidate.rsbp"), str(folder / "report.json")
                reference = Path("evidence/07/interfaces/sdk") / case / "sdk-results.json"
                expected = json.loads(reference.read_text(encoding="utf-8"))
                requests = {
                    "design_query": dict(blueprint=bp, report=report, port="outB"),
                    "trace_read": {"report": report, "port": "outB", "from": 0, "to": 12},
                    "source_locate": dict(blueprint=bp, instance="b.path.bed", pos=[2, 1, 0]),
                }
                results = {}
                for name, args in requests.items():
                    response = await client.call_tool(name, args)
                    if response.isError or response.structuredContent != expected[name]:
                        raise ValueError(f"{case} {name} did not match {reference}")
                    results[name] = response.structuredContent
                query = results["design_query"]
                rows.append(dict(case=case, requests=requests, matched=str(reference),
                                 candidateId=query["candidateId"], specId=query["specId"],
                                 runId=query["runId"], status=query["status"],
                                 riseGt=query["observedEdges"]["default.outB.firstRise"],
                                 samples=len(results["trace_read"]["samples"]),
                                 location=results["source_locate"]["machinePos"],
                                 delay=results["source_locate"]["sources"]["delay"]))
            print(json.dumps(dict(command="rsl.bat mcp", client="mcp "+version("mcp"),
                                  protocol=hello.protocolVersion, server=hello.serverInfo.name,
                                  tools=[tool.name for tool in tools.tools], cases=rows),
                             ensure_ascii=False, indent=2))


if __name__ == "__main__":
    asyncio.run(main())
