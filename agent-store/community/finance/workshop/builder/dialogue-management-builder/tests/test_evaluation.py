"""FEAT-006：回放评测与审核式自优化回归。

覆盖 VER-601（确定性回放）、VER-602（三态判定）、VER-603（失败定位）、
VER-604（建议 pending_review）、VER-605/606（对比与回滚）。
"""

from __future__ import annotations

import json
import hashlib
from dataclasses import asdict
from pathlib import Path  # noqa: E402

_BUILDER = Path(__file__).resolve().parents[1]
_SAMPLE = _BUILDER / "data" / "sample"

from dialogue_management_builder.evaluation import (  # noqa: E402
    EvaluationSample, ReplayEngine, SampleResult, TurnTrace,
    build_report, compare_reports, generate_suggestions, load_samples,
)
from finance_builder_base.evaluation import (  # noqa: E402
    AcceptanceRule, EvaluationConclusion, RuleGroup, RuleOperator,
)
from finance_builder_base import ResourceKind, ResourceRef  # noqa: E402
from dialogue_management_builder.intent_system import (  # noqa: E402
    IntentSystemConfig, load_intent_system,
)
from dialogue_management_builder.interruption import load_global_events  # noqa: E402
from dialogue_management_builder.latency import load_latency_config  # noqa: E402
from dialogue_management_builder.release import RunManager  # noqa: E402
from dialogue_management_builder.store import VersionedStore  # noqa: E402



def build_engine(tmp_path):
    store = VersionedStore(tmp_path / "store")
    for kind, filename in {
        "cluster": "clusters.json", "template": "templates.json",
        "script": "scripts.json", "voice": "voices.json",
        "node": "nodes.json", "flow": "flows.json",
    }.items():
        store.load_json_file(kind, _SAMPLE / filename)
    manager = RunManager(store)
    engine = load_intent_system(_SAMPLE / "intents.json")
    intent_config = IntentSystemConfig.model_validate(
        engine.config.model_dump())
    interrupts = load_global_events(_SAMPLE / "global_events.json")
    latency_config = load_latency_config(_SAMPLE / "latency_config.json")
    return ReplayEngine(store, manager, engine, intent_config,
                        interrupts, latency_config)


def load_eval_samples() -> list[EvaluationSample]:
    path = _SAMPLE / "eval_samples.json"
    return load_samples(
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator=path.name,
            sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
            media_type="application/json",
        ),
        _SAMPLE,
    )


class TestReplayDeterminism:
    """TEST-002：同一测试集两遍回放轨迹一致（VER-601 确定性）。"""

    @staticmethod
    def test_replay_deterministic(tmp_path):
        eng = build_engine(tmp_path)
        samples = load_eval_samples()
        s1 = [eng.replay_sample(sample, "det-a").conclusion for sample in samples]
        s2 = [eng.replay_sample(sample, "det-b").conclusion for sample in samples]
        assert s1 == s2, "确定性回放：同输入同结论"

    @staticmethod
    def test_base_engine_freezes_dataset_and_candidate(tmp_path, monkeypatch):
        eng = build_engine(tmp_path)
        samples = load_eval_samples()[:2]
        original = eng.store.latest_version
        calls = []

        def latest(kind, entity_id):
            calls.append((kind, entity_id))
            if len(calls) > 1:
                raise AssertionError("逐样本重新选择最新版本")
            return original(kind, entity_id)

        monkeypatch.setattr(eng.store, "latest_version", latest)
        first = eng.evaluate(samples)
        monkeypatch.setattr(eng.store, "latest_version", original)
        second = eng.evaluate(samples)
        assert first.snapshot_id == second.snapshot_id
        assert first.config_digest == second.config_digest
        assert first.base_report.progress.completed == len(samples)
        assert first.base_report.conclusion is EvaluationConclusion.INDETERMINATE
        assert [asdict(item) for item in first.sample_results] == [
            asdict(item) for item in second.sample_results]
        assert all(item.manifest_sha256 and item.input_snapshot
                   for item in first.sample_results)

    @staticmethod
    def test_missing_flow_is_not_executed_in_base_report(tmp_path):
        eng = build_engine(tmp_path)
        ghost = EvaluationSample(sample_id="GHOST", flow_id="FL-GHOST",
                                 turns=[{"utterance": "合成测试"}])
        report = eng.evaluate([ghost])
        assert report.not_executed_count == 1
        assert report.base_report.samples[0].matched is None
        assert next(metric for metric in report.base_report.metrics
                    if metric.name == "sample_pass_rate").value is None

    @staticmethod
    def test_missing_flow_cannot_pass_explicit_business_rule(tmp_path):
        eng = build_engine(tmp_path)
        valid = load_eval_samples()[1]
        ghost = EvaluationSample(sample_id="GHOST", flow_id="FL-GHOST",
                                 turns=[{"utterance": "合成测试"}])
        rules = RuleGroup(logic="all", rules=(AcceptanceRule(
            metric="risk_miss_rate", operator=RuleOperator.EQ,
            threshold=0.0),))
        report = eng.evaluate([valid, ghost], acceptance=rules)
        assert report.base_report.conclusion is EvaluationConclusion.FAILED
        assert next(metric for metric in report.base_report.metrics
                    if metric.name == "execution_rate").value == 0.5

    @staticmethod
    def test_explicit_acceptance_rule_is_applied(tmp_path):
        eng = build_engine(tmp_path)
        rule = RuleGroup(logic="all", rules=(AcceptanceRule(
            metric="risk_miss_rate", operator=RuleOperator.EQ,
            threshold=0.0),))
        report = eng.evaluate(load_eval_samples(), acceptance=rule)
        assert report.base_report.conclusion is EvaluationConclusion.FAILED


class TestAssertions:
    """TEST-004：五类指标与三态判定。"""

    @staticmethod
    def test_risk_miss_detection(tmp_path):
        eng = build_engine(tmp_path)
        samples = [s for s in load_eval_samples()
                   if s.sample_id == "EVAL-002"]
        result = eng.replay_sample(samples[0], "risk-test")
        assert result.conclusion in ("PASS", "FAIL")

    @staticmethod
    def test_five_metrics_use_real_trace_and_expected_labels(tmp_path):
        eng = build_engine(tmp_path)
        report = eng.evaluate(load_eval_samples())
        metrics = {item.name: item for item in report.base_report.metrics}
        assert report.risk_miss_count >= 1
        assert report.wrong_route_count >= 1
        assert report.script_gap_count >= 1
        assert report.high_latency_count >= 1
        assert metrics["risk_miss_rate"].numerator == report.risk_miss_count
        assert metrics["latency_p95_ms"].value == report.p95_ms
        assert metrics["timeout_degradation_rate"].denominator > 0
        bad = next(item for item in report.failed_samples
                   if item["sample_id"] == "EVAL-007")
        assert bad["input"] and bad["trace"] and bad["manifest_sha256"]
        assert any("风险事件漏检" in reason for reason in bad["reasons"])
        assert bad["trace"][0]["latency_breakdown"]["total_ms"] >= 0
        assert "ignored_intents" in bad["trace"][0]
        interrupted = next(item for item in report.sample_results
                           if item.sample_id == "EVAL-002")
        assert "action" in interrupted.trace[0].interrupted
        assert json.loads(json.dumps(report.to_dict()))["snapshot_id"] == \
            report.snapshot_id

    @staticmethod
    def test_strategy_conflict_detects_contradictory_choice():
        trace = TurnTrace(turn_no=1, utterance="合成测试", action="clarify",
                          chosen_script="SK-1", channel="regular",
                          degraded=False, degrade_reason="",
                          gate_outcome="released", latency_ms=100,
                          candidates=[{"script_id": "SK-1",
                                       "reason": "duplicate"}])
        result = SampleResult(sample_id="CONFLICT", category="synthetic",
                              conclusion="FAIL", trace=[trace])
        report = build_report([result])
        assert report.strategy_conflict_count == 1

    @staticmethod
    def test_no_applicable_event_is_unassessed_not_zero(tmp_path):
        eng = build_engine(tmp_path)
        report = eng.evaluate(load_eval_samples()[:1])
        metric = next(item for item in report.base_report.metrics
                      if item.name == "risk_miss_rate")
        assert metric.denominator == 0
        assert metric.value is None


class TestGovernanceErrorNotExecuted:
    """R3：治理错误 → NOT_EXECUTED（非 FAIL），样本未能完整执行。

    使用 monkeypatch 强制 decide_with_latency 抛出 DialogueGovernanceError，
    精确断言 NOT_EXECUTED 分类语义（评审 R4 修复回归）。
    """

    @staticmethod
    def test_governance_error_returns_not_executed(tmp_path, monkeypatch):
        eng = build_engine(tmp_path)

        class _ExplodingInterrupts:
            pass

        def _raise(*args, **kwargs):
            from dialogue_management_builder.errors import (
                DialogueGovernanceError, RESOLUTION_FAILED)
            raise DialogueGovernanceError(
                RESOLUTION_FAILED, "评测强制异常：模拟治理错误")

        monkeypatch.setattr(
            "dialogue_management_builder.evaluation.decide_with_latency",
            _raise)
        samples = load_eval_samples()
        result = eng.replay_sample(samples[0], "gov-error-test")
        assert result.conclusion == "NOT_EXECUTED"
        assert result.failure_reasons
        assert "治理错误" in result.failure_reasons[0] or \
            "RESOLUTION_FAILED" in result.failure_reasons[0]

    @staticmethod
    def test_not_executed_on_missing_flow(tmp_path):
        """流程未登记 → NOT_EXECUTED。"""
        eng = build_engine(tmp_path)
        ghost = EvaluationSample(
            sample_id="GHOST", flow_id="FL-GHOST",
            turns=[{"utterance": "测试"}])
        result = eng.replay_sample(ghost, "ghost-run")
        assert result.conclusion == "NOT_EXECUTED"
        assert "未登记" in result.failure_reasons[0]

    @staticmethod
    def test_corrupt_latency_config_fails_closed(tmp_path):
        eng = build_engine(tmp_path)
        eng.latency_config.channels.pop("complex")
        sample = next(item for item in load_eval_samples()
                      if item.sample_id == "EVAL-008")
        result = eng.replay_sample(sample, "corrupt-latency")
        assert result.conclusion == "NOT_EXECUTED"
        assert "RESOLUTION_FAILED" in result.failure_reasons[0]


class TestSuggestions:
    """TEST-006：优化建议 pending_review 且含证据引用。"""

    @staticmethod
    def test_suggestions_pending_review(tmp_path):
        eng = build_engine(tmp_path)
        samples = load_eval_samples()
        results = [eng.replay_sample(s, f"sg-{i}")
                   for i, s in enumerate(samples)]
        suggestions = generate_suggestions(results)
        for s in suggestions:
            assert s["status"] == "pending_review"
            assert s["evidence"]

    @staticmethod
    def test_suggestions_never_change_runnable_assets(tmp_path):
        eng = build_engine(tmp_path)
        kinds_to_check = ("flow", "node", "script")
        before = json.dumps({kind: eng.store.all(kind) for kind in kinds_to_check}, sort_keys=True)
        report = eng.evaluate(load_eval_samples())
        kinds = {item["type"] for item in report.suggestions}
        assert {"risk_rule", "route_adjustment"}.issubset(kinds)
        assert all(item["status"] == "pending_review"
                   and item["sample_id"] and item["manifest_sha256"]
                   for item in report.suggestions)
        after = json.dumps({kind: eng.store.all(kind) for kind in kinds_to_check}, sort_keys=True)
        assert before == after

    @staticmethod
    def test_not_executed_partial_trace_does_not_suggest_asset_changes():
        partial = SampleResult(
            sample_id="INCOMPLETE", category="synthetic",
            conclusion="NOT_EXECUTED", failure_reasons=["治理错误"],
            trace=[TurnTrace(
                turn_no=1, utterance="合成测试", action="clarify",
                chosen_script="SK-1", channel="regular", degraded=False,
                degrade_reason="", gate_outcome="released",
                consecutive_unmatched=1)],
            consecutive_unmatched_final=1)
        assert generate_suggestions([partial]) == []

    @staticmethod
    def test_released_outputs_are_approved_assets(tmp_path):
        eng = build_engine(tmp_path)
        report = eng.evaluate(load_eval_samples())
        released = []
        for sample in report.sample_results:
            released.extend(turn for turn in sample.trace if turn.gate_outcome == "released")
        assert released
        for turn in released:
            record = turn.gate["record"]
            script = eng.store.get("script", record["script_id"],
                                   record["script_version"])
            assert script["status"] == "approved"


class TestConfigComparison:
    """TEST-008：配置版本对比。"""

    @staticmethod
    def test_compare_reports_diff(tmp_path):
        eng = build_engine(tmp_path)
        old = eng.evaluate(load_eval_samples())
        eng.latency_config.channels["complex"].budget_ms = 2500
        new = eng.evaluate(load_eval_samples())
        result = compare_reports(old, new)
        assert result["comparable"] is True
        assert result["snapshot_id"] == old.snapshot_id == new.snapshot_id
        assert result["old_config_digest"] != result["new_config_digest"]
        assert "high_latency_count" in result["diffs"]

    @staticmethod
    def test_different_dataset_or_rule_is_not_comparable(tmp_path):
        eng = build_engine(tmp_path)
        old = eng.evaluate(load_eval_samples())
        shorter = eng.evaluate(load_eval_samples()[:2])
        assert compare_reports(old, shorter)["comparable"] is False
        changed_rule = eng.evaluate(load_eval_samples(), acceptance=RuleGroup(
            logic="all", rules=(AcceptanceRule(
                metric="risk_miss_rate", operator=RuleOperator.EQ,
                threshold=0.0),)))
        assert compare_reports(old, changed_rule)["comparable"] is False

    @staticmethod
    def test_rollback_pins_original_manifest(tmp_path):
        from dialogue_management_builder.errors import DialogueGovernanceError
        from dialogue_management_builder.models import CallFlow

        eng = build_engine(tmp_path)
        samples = load_eval_samples()[:1]
        original = eng.evaluate(samples)
        source = eng.store.get("flow", "FL-COLLECT", 1)
        eng.store.register("flow", CallFlow.model_validate({
            **source, "version": 2, "content_sha256": ""}))
        newer = eng.evaluate(samples)
        assert newer.config_digest != original.config_digest
        assert eng.rollback("FL-COLLECT", 1)
        restored = eng.evaluate(samples)
        assert restored.config_digest == original.config_digest
        assert restored.sample_results[0].manifest_sha256 == \
            original.sample_results[0].manifest_sha256
        try:
            eng.rollback("FL-COLLECT", 999)
        except DialogueGovernanceError as exc:
            assert exc.code == "RESOLUTION_FAILED"
        else:
            raise AssertionError("缺失回滚版本必须失败关闭")
