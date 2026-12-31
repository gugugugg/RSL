"""Offline RSL client. Both transports launch an independent local Java process."""

from __future__ import annotations

import json
import os
from pathlib import Path
from subprocess import PIPE, Popen
from threading import Lock
from typing import Any, Mapping, Sequence


class RslError(RuntimeError):
    """A protocol or operation failure, with the original structured error."""

    def __init__(self, error: Any):
        self.error = error
        super().__init__(error.get("message", str(error)) if isinstance(error, dict) else str(error))


def _installed_command() -> list[str]:
    executable = os.environ.get("RSL_BIN")
    if executable:
        return [executable]
    root = Path(__file__).resolve().parents[2]
    if os.name == "nt" and (root / "rsl.bat").is_file():
        return [str(root / "rsl.bat")]
    install = root / "rsl-tools" / "build" / "install" / "rsl"
    if (install / "lib").is_dir():
        java = Path(os.environ["JAVA_HOME"]) / "bin" / "java" if os.environ.get("JAVA_HOME") else "java"
        return [str(java), "-cp", str(install / "lib" / "*"), "dev.rsl.tools.Main"]
    return ["rsl.bat" if os.name == "nt" else "rsl"]


def _encode(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False, default=os.fspath)


class Client:
    """Use as a context manager. Command arguments exclude the serve/mcp subcommand."""

    def __init__(self, command: Sequence[str] | str | os.PathLike | None = None, *,
                 cwd: os.PathLike | str | None = None, mcp: bool = False,
                 journal: os.PathLike | str | None = None):
        if command is None:
            command = _installed_command()
        if isinstance(command, (str, os.PathLike)):
            command = [os.fspath(command)]
        self.mode = "mcp" if mcp else "serve"
        self._sequence = 0
        self._lock = Lock()
        self._journal = Path(journal) if journal is not None else None
        if self._journal is not None:
            self._journal.parent.mkdir(parents=True, exist_ok=True)
        self._process = Popen([*command, self.mode], stdin=PIPE, stdout=PIPE,
                              text=True, encoding="utf-8", cwd=cwd)
        self.server_info: dict = {}
        if mcp:
            try:
                initialized = self._rpc("initialize", {
                    "protocolVersion": "2025-11-25",
                    "capabilities": {},
                    "clientInfo": {"name": "rsl-python", "version": "0.1.0"},
                })
                if initialized["protocolVersion"] not in {"2025-11-25", "2025-06-18"}:
                    raise RslError(f"Unsupported MCP version {initialized['protocolVersion']}")
                self.server_info = initialized["serverInfo"]
                self._send({"jsonrpc": "2.0", "method": "notifications/initialized"})
            except BaseException:
                self.close()
                raise

    @property
    def pid(self) -> int:
        return self._process.pid

    def _record(self, direction: str, message: dict) -> None:
        if self._journal is not None:
            with self._journal.open("a", encoding="utf-8") as log:
                log.write(_encode({"pid": self.pid, "transport": self.mode,
                                   "direction": direction, "message": message}) + "\n")

    def _send(self, message: dict) -> None:
        if self._process.stdin.closed:
            raise RslError("Client is closed")
        self._record("request", message)
        self._process.stdin.write(_encode(message) + "\n")
        self._process.stdin.flush()

    def _exchange(self, message: dict) -> dict:
        with self._lock:
            self._sequence += 1
            message["id"] = self._sequence
            self._send(message)
            while True:
                line = self._process.stdout.readline()
                if not line:
                    raise RslError(f"RSL process {self.pid} closed stdout, exit code {self._process.poll()}")
                try:
                    response = json.loads(line)
                except json.JSONDecodeError as exc:
                    raise RslError("RSL process returned malformed JSON") from exc
                self._record("response", response)
                if self.mode == "mcp" and "method" in response and "id" not in response:
                    continue
                if response.get("id") != self._sequence:
                    raise RslError(f"Unexpected response ID {response.get('id')}")
                if "error" in response:
                    raise RslError(response["error"])
                if self.mode == "serve" and (response.get("schema") != 1 or response.get("ok") is not True):
                    raise RslError("Unsupported or invalid RSL response")
                if self.mode == "serve" and response.get("isError"):
                    raise RslError(response["result"])
                if self.mode == "mcp" and response.get("jsonrpc") != "2.0":
                    raise RslError("Expected JSON-RPC 2.0")
                return response["result"]

    def _rpc(self, method: str, params: dict) -> dict:
        return self._exchange({"jsonrpc": "2.0", "method": method, "params": params})

    def tools(self) -> list[dict]:
        """Read MCP tool names and schemas in server order."""
        if self.mode != "mcp":
            raise RslError("tools() requires mcp=True")
        return self._rpc("tools/list", {})["tools"]

    def call(self, op: str, arguments: Mapping[str, Any] | None = None, **kwargs: Any) -> dict:
        """Call any shared operation. A recorded simulation FAIL is a successful read."""
        args = dict(arguments or {})
        overlap = args.keys() & kwargs.keys()
        if overlap:
            raise ValueError(f"Repeated argument: {sorted(overlap)[0]}")
        args.update(kwargs)
        if self.mode == "serve":
            return self._exchange({"schema": 1, "op": op, "args": args})
        result = self._rpc("tools/call", {"name": op, "arguments": args})
        value = result.get("structuredContent")
        if value is None:
            value = json.loads(result["content"][0]["text"])
        if result.get("isError"):
            raise RslError(value.get("error", value))
        return value

    def _invoke(self, op: str, **args: Any) -> dict:
        return self.call(op, {key: value for key, value in args.items() if value is not None})

    def project_inspect(self, project=None) -> dict:
        return self._invoke("project_inspect", project=project)

    def project_export(self, blueprint, out, *, project=None, spec=None, spec_id=None,
                       spec_from_run=None, extras=None, revision=None, runs=None, compact=None) -> dict:
        """Set compact=True to export embedded observations without a legacy copy."""
        return self._invoke("project_export", project=project, blueprint=blueprint, out=out, spec=spec,
                            specId=spec_id, specFromRun=spec_from_run, extras=extras, revision=revision,
                            runs=runs, compact=compact)

    def project_import(self, archive, out) -> dict:
        return self._invoke("project_import", archive=archive, out=out)

    def structure_export(self, blueprint, out, *, project=None) -> dict:
        return self._invoke("structure_export", blueprint=blueprint, out=out, project=project)

    def structure_import(self, source, out, *, project=None, dimension=None, offset=None) -> dict:
        return self._invoke("structure_import", source=source, out=out, project=project, dimension=dimension, offset=offset)

    def library_promote(self, id, version, *, project=None) -> dict:
        return self._invoke("library_promote", id=id, version=version, project=project)

    def lock_preview(self, project=None, *, semantic_revision=None) -> dict:
        return self._invoke("lock_preview", project=project, semanticRevision=semantic_revision)

    def lock_update(self, project=None, *, semantic_revision=None, out=None) -> dict:
        return self._invoke("lock_update", project=project, semanticRevision=semantic_revision, out=out)

    def library_search(self, query=None, *, project=None, tags=None, version=None, interfaces=None,
                       max_volume=None, kind=None, tier=None, conditions=None, shape=None, max_width=None,
                       max_height=None, max_depth=None, max_delay_gt=None, interface_version=None,
                       package_version=None, include_candidates=None, candidates=None,
                       profile_id=None, orientation=None, parameters=None, environment=None, spec_id=None,
                       package=None, id=None, entry=None, orientation_supported=None, loader=None, category=None) -> dict:
        return self._invoke("library_search", query=query, project=project, tags=tags, version=version,
                            interfaces=interfaces, maxVolume=max_volume, kind=kind, tier=tier, conditions=conditions,
                            shape=shape, maxWidth=max_width, maxHeight=max_height, maxDepth=max_depth,
                            maxDelayGt=max_delay_gt, interfaceVersion=interface_version, packageVersion=package_version,
                            includeCandidates=include_candidates, candidates=candidates,
                            profileId=profile_id, orientation=orientation, parameters=parameters, environment=environment,
                            specId=spec_id, package=package, id=id, entry=entry, orientationSupported=orientation_supported,
                            loader=loader, category=category)

    def library_compare(self, names, *, project=None) -> dict:
        return self._invoke("library_compare", project=project, names=names)

    def design_check(self, *, project=None, source=None, entry=None, test=None, parameters=None,
                     test_parameters=None, ast=None, budget=None, root_job_id=None, revision=None, profile_id=None) -> dict:
        return self._invoke("design_check", project=project, source=source, entry=entry, test=test, ast=ast,
                            revision=revision, profileId=profile_id, parameters=parameters, testParameters=test_parameters, budget=budget, rootJobId=root_job_id)

    def logic_preview(self, project, test, *, test_parameters=None, revision=None, profile_id=None,
                      budget=None, root_job_id=None) -> dict:
        """Submit a logic-only job. Read checkpoints with job_result(view="logic")."""
        return self._invoke("logic_preview", project=project, test=test, testParameters=test_parameters,
                            revision=revision, profileId=profile_id, budget=budget, rootJobId=root_job_id)

    def circuit_preview(self, project, candidate_id, spec_id, *, root_job_id=None, budget=None) -> dict:
        """Submit a compiled circuit and frozen spec. Read checks with job_result(view="circuit")."""
        return self._invoke("circuit_preview", project=project, candidateId=candidate_id, specId=spec_id,
                            rootJobId=root_job_id, budget=budget)

    def design_compile(self, entry=None, *, project=None, test=None, out=None, parameters=None, revision=None,
                       budget=None, spec=None, spec_id=None, spec_from_run=None, test_parameters=None,
                       root_job_id=None, incremental_from=None, site=None, profile_id=None,
                       farm_plan=None, farm_slots=None) -> dict:
        return self._invoke("design_compile", project=project, entry=entry, test=test, out=out, revision=revision,
                            parameters=parameters, budget=budget, spec=spec, testParameters=test_parameters,
                            specId=spec_id, specFromRun=spec_from_run, rootJobId=root_job_id, incrementalFrom=incremental_from,
                            site=site, profileId=profile_id, farmPlan=farm_plan, farmSlots=farm_slots)

    def design_optimize(self, *, project=None, entry=None, budget=None, objectives=None, root_job_id=None,
                        parameters=None, variants=None, test=None, spec=None, test_parameters=None,
                        spec_id=None, spec_from_run=None, ranking=None, scales=None, weights=None,
                        sites=None, reports=None, revision=None, plan=None, samples=None, paired_sites=None,
                        directions=None, aggregates=None, constraints=None, profile_id=None, blueprint=None, site=None) -> dict:
        return self._invoke("design_optimize", project=project, entry=entry, budget=budget, objectives=objectives,
                            parameters=parameters, variants=variants, test=test, spec=spec, revision=revision,
                            ranking=ranking, scales=scales, weights=weights, sites=sites, reports=reports,
                            plan=plan, samples=samples, pairedSites=paired_sites, directions=directions,
                            aggregates=aggregates, constraints=constraints, profileId=profile_id, blueprint=blueprint, site=site,
                            specId=spec_id, specFromRun=spec_from_run,
                            testParameters=test_parameters, rootJobId=root_job_id)

    def design_ir(self, stage, *, project=None, entry=None, test=None, parameters=None, test_parameters=None,
                  checkpoint=None, compare=None, out=None, blueprint=None, budget=None, root_job_id=None, new_task=None) -> dict:
        return self._invoke("design_ir", stage=stage, project=project, entry=entry, test=test, parameters=parameters,
                            testParameters=test_parameters, compare=compare, out=out, blueprint=blueprint,
                            budget=budget, rootJobId=root_job_id, newTask=new_task, **{"from": checkpoint})

    def spec_freeze(self, blueprint=None, *, project=None, test=None, test_parameters=None, revision=None,
                    tests=None, group=None, bindings=None, budget=None, root_job_id=None) -> dict:
        return self._invoke("spec_freeze", blueprint=blueprint, project=project, test=test,
                            testParameters=test_parameters, revision=revision, tests=tests, group=group, bindings=bindings,
                            budget=budget, rootJobId=root_job_id)

    def acceptance_review(self, reports, *, project=None, blueprint=None, candidate_id=None,
                          bindings=None, spec=None, spec_id=None, spec_from_run=None) -> dict:
        return self._invoke("acceptance_review", project=project, blueprint=blueprint, candidateId=candidate_id,
                            bindings=bindings, spec=spec, specId=spec_id, specFromRun=spec_from_run, reports=reports)

    def spec_read(self, spec=None, *, project=None, spec_id=None, spec_from_run=None, blueprint=None, bindings=None) -> dict:
        return self._invoke("spec_read", spec=spec, project=project, blueprint=blueprint, bindings=bindings,
                             specId=spec_id, specFromRun=spec_from_run)

    def sim_run(self, blueprint=None, *, project=None, test=None, spec=None, report=None, offline=None,
                budget=None, results=None, debug=None, test_parameters=None, revision=None, group=None,
                bindings=None, spec_id=None, spec_from_run=None, tests=None, root_job_id=None,
                checkpoints=None, trial=None, profile=None) -> dict:
        return self._invoke("sim_run", blueprint=blueprint, project=project, test=test, spec=spec,
                            report=report, offline=offline, budget=budget, results=results, debug=debug,
                            testParameters=test_parameters, revision=revision, group=group, bindings=bindings,
                            specId=spec_id, specFromRun=spec_from_run, tests=tests, rootJobId=root_job_id,
                            checkpoints=checkpoints, trial=trial, profile=profile)

    def sim_batch(self, blueprint, *, project=None, test=None, spec=None, cases=None, spec_from_run=None,
                  offline=None, results=None, test_parameters=None, budget=None, root_job_id=None) -> dict:
        return self._invoke("sim_batch", blueprint=blueprint, project=project, test=test, spec=spec,
                            cases=cases, offline=offline, results=results, testParameters=test_parameters,
                            specFromRun=spec_from_run, budget=budget, rootJobId=root_job_id)

    def sim_branch(self, run_id, at, inputs, *, project=None, trial=None, environment=None, offline=None,
                   budget=None, root_job_id=None) -> dict:
        return self._invoke("sim_branch", runId=run_id, at=at, inputs=inputs, project=project, trial=trial,
                            environment=environment, offline=offline, budget=budget, rootJobId=root_job_id)

    def history_show(self, run_id, at, *, project=None, phase=None, trial=None) -> dict:
        return self._invoke("history_show", runId=run_id, at=at, project=project, phase=phase, trial=trial)

    def history_compare(self, parent, child, *, project=None, at=None, trial=None) -> dict:
        return self._invoke("history_compare", parent=parent, child=child, project=project, at=at, trial=trial)

    def history_restore(self, run_id, at, *, project=None, trial=None, environment=None, snapshot=None,
                        offline=None, budget=None, root_job_id=None) -> dict:
        return self._invoke("history_restore", runId=run_id, at=at, project=project, trial=trial, environment=environment,
                            snapshot=snapshot, offline=offline, budget=budget, rootJobId=root_job_id)

    def logistics_review(self, events, queries, *, checks=None, samples=None, semantic_revision=None,
                         gaps=None, operations=None, facts=None) -> dict:
        return self._invoke("logistics_review", events=events, queries=queries, checks=checks, samples=samples,
                            semanticRevision=semantic_revision, gaps=gaps, operations=operations, facts=facts)

    def farm_statistics(self, plan, samples) -> dict:
        return self._invoke("farm_statistics", plan=plan, samples=samples)

    def installation_read(self, blueprint=None, *, project=None, bindings=None, spec=None, spec_id=None,
                          spec_from_run=None, part_id=None, offset=None, limit=None) -> dict:
        return self._invoke("installation_read", blueprint=blueprint, project=project, bindings=bindings, spec=spec,
                            specId=spec_id, specFromRun=spec_from_run, partId=part_id, offset=offset, limit=limit)

    def space_resolve(self, blueprint, *, project=None, part_id=None, source_part=None, instance=None,
                      local=None, world=None, mount=None, point=None, velocity=None) -> dict:
        return self._invoke("space_resolve", blueprint=blueprint, project=project, partId=part_id,
                            sourcePart=source_part, instance=instance, local=local, world=world, mount=mount,
                            point=point, velocity=velocity)

    def design_query(self, blueprint, *, project=None, report=None, port=None, instance=None, network=None,
                     minimum=None, maximum=None, part_id=None, offset=None, limit=None, pos=None) -> dict:
        return self._invoke("design_query", blueprint=blueprint, project=project, report=report, port=port,
                            instance=instance, network=network, min=minimum, max=maximum, partId=part_id, pos=pos,
                            offset=offset, limit=limit)

    def trace_read(self, report, *, port=None, start=None, end=None, trial=None, project=None, blueprint=None,
                   offset=None, limit=None, part_id=None, pos=None, event=None, network=None, cursor=None,
                   view=None, phase=None, instance=None, out=None, minimum=None, maximum=None,
                   evidence_ref=None, page_ref=None) -> dict:
        return self._invoke("trace_read", report=report, port=port, trial=trial, offset=offset, limit=limit,
                            project=project, blueprint=blueprint, partId=part_id, pos=pos, event=event, network=network,
                            cursor=cursor, view=view, phase=phase, instance=instance, out=out, min=minimum, max=maximum,
                            evidenceRef=evidence_ref, pageRef=page_ref,
                            **{"from": start, "to": end})

    def source_locate(self, blueprint=None, *, instance=None, pos=None, port=None, part_id=None, project=None, state=None,
                      slot=None, entity=None, network=None, report=None, trial=None, event=None,
                      offset=None, limit=None, start=None, end=None, candidate_id=None, view=None, symbol=None,
                      symbol_ref=None, word=None, bit=None, page_ref=None) -> dict:
        return self._invoke("source_locate", blueprint=blueprint, instance=instance, pos=pos, project=project,
                            candidateId=candidate_id, view=view, symbol=symbol, symbolRef=symbol_ref,
                            word=word, bit=bit, pageRef=page_ref,
                            port=port, partId=part_id, state=state, slot=slot, entity=entity, network=network,
                            report=report, trial=trial, event=event, offset=offset, limit=limit, **{"from": start, "to": end})

    def blueprint_read(self, blueprint, *, project=None, section=None, part=None, full=None) -> dict:
        return self._invoke("blueprint_read", blueprint=blueprint, project=project, part=part, section=section, full=full)

    def design_diff(self, parent, child, *, project=None, section=None, part=None, view=None,
                    spec=None, role=None, page_ref=None, offset=None, limit=None) -> dict:
        """Use view='impact' to inspect physical changes and optionally select a frozen specification."""
        return self._invoke("design_diff", parent=parent, child=child, project=project, part=part, section=section,
                            view=view, spec=spec, role=role, pageRef=page_ref, offset=offset, limit=limit)

    def profile_compare(self, blueprint, profile, *, compiled_profile=None, project=None, spec=None) -> dict:
        return self._invoke("profile_compare", blueprint=blueprint, profile=profile, compiledProfile=compiled_profile,
                            project=project, spec=spec)

    def reuse_check(self, blueprint, *, project=None, parent=None, spec=None, parent_spec=None, profile=None,
                    compiled_profile=None, report=None, run_id=None, reports=None, fresh=None) -> dict:
        return self._invoke("reuse_check", blueprint=blueprint, project=project, parent=parent, spec=spec,
                            parentSpec=parent_spec, profile=profile, compiledProfile=compiled_profile,
                            report=report, runId=run_id, reports=reports, fresh=fresh)

    def design_patch_preview(self, base_revision, changes, *, blueprint, project=None, spec=None, test=None,
                             budget=None, root_job_id=None, spec_id=None, spec_from_run=None, report=None,
                             authorization=None, actor=None, role=None) -> dict:
        return self._invoke("design_patch_preview", baseRevision=base_revision, changes=changes, project=project,
                            blueprint=blueprint, spec=spec, test=test, budget=budget, rootJobId=root_job_id,
                            specId=spec_id, specFromRun=spec_from_run, report=report, authorization=authorization, actor=actor, role=role)

    def design_patch(self, base_revision, changes, *, blueprint, project=None, spec=None, test=None,
                     out=None, budget=None, root_job_id=None, spec_id=None, spec_from_run=None, report=None,
                     authorization=None, actor=None, proposal_id=None, role=None) -> dict:
        return self._invoke("design_patch", baseRevision=base_revision, changes=changes, project=project,
                            blueprint=blueprint, spec=spec, test=test, out=out, budget=budget, rootJobId=root_job_id,
                            specId=spec_id, specFromRun=spec_from_run, report=report, authorization=authorization,
                            actor=actor, proposalId=proposal_id, role=role)

    def candidate_save(self, blueprint, *, project=None, report=None, name=None, version=None,
                       spec=None, test=None, reports=None, source=None, spec_id=None, spec_from_run=None) -> dict:
        return self._invoke("candidate_save", blueprint=blueprint, project=project, report=report,
                            name=name, version=version, spec=spec, test=test, reports=reports, source=source,
                            specId=spec_id, specFromRun=spec_from_run)

    def design_diagnose(self, project, report, *, blueprint=None, candidate_id=None, role=None,
                        view=None, section=None, problem_ref=None, page_ref=None, offset=None, limit=None,
                        trial=None, plan_check_index=None) -> dict:
        """Use view='explain' for a sealed member, section='flow' for one trial and plan check."""
        return self._invoke("design_diagnose", project=project, report=report, blueprint=blueprint,
                            candidateId=candidate_id, role=role, view=view, section=section,
                            problemRef=problem_ref, pageRef=page_ref, offset=offset, limit=limit,
                            trial=trial, planCheckIndex=plan_check_index)

    def design_repair_preview(self, project, report, *, blueprint=None, candidate_id=None, role=None,
                              actor=None, authorization=None, budget=None, root_job_id=None, background=None) -> dict:
        return self._invoke("design_repair_preview", project=project, report=report, blueprint=blueprint,
                            candidateId=candidate_id, role=role, actor=actor, authorization=authorization,
                            budget=budget, rootJobId=root_job_id, background=background)

    def design_repair(self, project, report, *, blueprint=None, candidate_id=None, role=None, actor=None,
                      authorization=None, proposal_id=None, budget=None, root_job_id=None, offline=None,
                      checkpoints=None, trial=None) -> dict:
        """Reproduce a fault, apply an authorized change and rerun the frozen specification."""
        return self._invoke("design_repair", project=project, report=report, blueprint=blueprint,
                            candidateId=candidate_id, role=role, actor=actor, authorization=authorization,
                            proposalId=proposal_id, budget=budget, rootJobId=root_job_id, offline=offline,
                            checkpoints=checkpoints, trial=trial)

    def design_route_repair(self, project, blueprint, scene=None, authorized_networks=None, *,
                               base_revision=None, spec=None, budget=None, root_job_id=None, compare_full=None,
                               report=None, test=None, group=None, bindings=None, interference=None,
                               spec_id=None, spec_from_run=None) -> dict:
        return self._invoke("design_route_repair", project=project, blueprint=blueprint, scene=scene,
                            authorizedNetworks=authorized_networks, baseRevision=base_revision, spec=spec,
                            budget=budget, rootJobId=root_job_id, report=report, interference=interference,
                            test=test, group=group, bindings=bindings, specId=spec_id,
                            specFromRun=spec_from_run, compareFull=compare_full)

    def design_impl_repair(self, project, blueprint, report, instance, base_revision, *,
                              implementations=None, spec=None, budget=None, root_job_id=None, role=None,
                              spec_id=None, spec_from_run=None, actor=None, authorization=None) -> dict:
        return self._invoke("design_impl_repair", project=project, blueprint=blueprint, report=report,
                            instance=instance, baseRevision=base_revision, implementations=implementations,
                            spec=spec, budget=budget, rootJobId=root_job_id, role=role, specId=spec_id,
                            specFromRun=spec_from_run, actor=actor, authorization=authorization)

    def deployment_view(self, blueprint, world, deployment_id, plan_revision, out, *,
                        project=None, spec=None, test=None) -> dict:
        """Copy an existing deployment from a stopped local world for a separate trial."""
        return self._invoke("deployment_view", blueprint=blueprint, world=world,
                            deploymentId=deployment_id, planRevision=plan_revision, out=out,
                            project=project, spec=spec, test=test)

    def projection_preview(self, blueprint, *, name=None, target=None, mode=None, up=None, forward=None,
                           mirror=None, placement_id=None, session_id, mounts=None, anchor=None, project=None) -> dict:
        return self._invoke("projection_preview", blueprint=blueprint, name=name, target=target, mode=mode, up=up,
                            forward=forward, mirror=mirror, placementId=placement_id, sessionId=session_id,
                            mounts=mounts, anchor=anchor, project=project)

    def build_plan(self, blueprint, *, name=None, target=None, mode=None, up=None, forward=None,
                   mirror=None, placement_id=None, session_id, mounts=None, anchor=None, project=None) -> dict:
        return self._invoke("build_plan", blueprint=blueprint, name=name, target=target, mode=mode, up=up,
                            forward=forward, mirror=mirror, placementId=placement_id, sessionId=session_id,
                            mounts=mounts, anchor=anchor, project=project)

    def build_apply(self, placement_id, plan_revision, session_id, *, count=None, candidate_id=None) -> dict:
        return self._invoke("build_apply", placementId=placement_id, planRevision=str(plan_revision),
                            sessionId=session_id, count=count, candidateId=candidate_id)

    def build_resume(self, placement_id, plan_revision, session_id, *, count=None, candidate_id=None) -> dict:
        return self._invoke("build_resume", placementId=placement_id, planRevision=str(plan_revision),
                            sessionId=session_id, count=count, candidateId=candidate_id)

    def build_status(self, placement_id, session_id, *, page=None, candidate_id=None) -> dict:
        return self._invoke("build_status", placementId=placement_id, sessionId=session_id, page=page, candidateId=candidate_id)

    def job_status(self, job_id, *, project=None) -> dict:
        return self._invoke("job_status", jobId=job_id, project=project)

    def job_events(self, job_id, *, after=0, limit=None, project=None) -> dict:
        return self._invoke("job_events", jobId=job_id, after=after, limit=limit, project=project)

    def job_pause(self, job_id, *, project=None) -> dict:
        return self._invoke("job_pause", jobId=job_id, project=project)

    def job_resume(self, job_id, *, project=None) -> dict:
        return self._invoke("job_resume", jobId=job_id, project=project)

    def job_cancel(self, job_id, *, project=None) -> dict:
        return self._invoke("job_cancel", jobId=job_id, project=project)

    def job_result(self, job_id, *, project=None, view=None, attempt=None, page_ref=None, offset=None, limit=None,
                   include_requirements=None) -> dict:
        """Read a summary, logic or circuit page. Keep attempt, page_ref and limit, then pass offset=next."""
        return self._invoke("job_result", jobId=job_id, project=project, view=view, attempt=attempt,
                            includeRequirements=include_requirements,
                            pageRef=page_ref, offset=offset, limit=limit)

    def close(self) -> None:
        if not self._process.stdin.closed:
            try:
                self._process.stdin.close()
            except BrokenPipeError:
                pass
        self._process.stdout.close()
        self._process.wait()

    def __enter__(self) -> Client:
        return self

    def __exit__(self, exc_type, exc_value, traceback) -> None:
        self.close()
