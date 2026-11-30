# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Verify graph provenance with fully synthetic ontology documents."""

import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase

from ontology.ontologies import OntologyManifest
from ontology.ontology_graph import build_ontology_graph


def _synthetic_package(root):
    (root / "operations").mkdir()
    (root / "objects").mkdir()
    (root / "operations" / "review.md").write_text(
        "# Synthetic review\n\nSee [[asset]] and [[followup]]. The request is discussed here.\n",
        encoding="utf-8",
    )
    (root / "operations" / "followup.md").write_text("# Synthetic followup\n", encoding="utf-8")
    (root / "objects" / "asset.md").write_text("# Synthetic asset\n\nA request is described.\n", encoding="utf-8")
    (root / "objects" / "request.md").write_text("# Synthetic request\n\nSee [[asset]].\n", encoding="utf-8")
    return OntologyManifest(
        kind="ontology-package",
        schema_version="0.1",
        id="knowledge_package_demo",
        name="Synthetic ontology",
        description="Synthetic graph provenance fixture",
        version="1.0.0",
        active_version="1.0.0",
        language="en",
        manifest_path=str(root / "manifest.yaml"),
        ontology_dir=str(root),
    )


class OntologyGraphProvenanceTests(TestCase):
    def setUp(self):
        temporary = TemporaryDirectory(prefix="ontology-graph-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.ontology = _synthetic_package(self.root)

    def test_generated_edges_distinguish_document_links_from_plain_text(self):
        graph = build_ontology_graph(ontology=self.ontology, ontology_dir=self.root)
        edges = {(edge["source"], edge["target"]): edge for edge in graph["edges"]}

        for source, target in [
            ("operation:review", "operation:followup"),
            ("operation:review", "object:asset"),
            ("object:request", "object:asset"),
        ]:
            self.assertEqual(edges[(source, target)]["origin"], "document_link")
            self.assertEqual(edges[(source, target)]["confidence"], "explicit")

        for source, target in [
            ("operation:review", "object:request"),
            ("object:asset", "object:request"),
        ]:
            self.assertEqual(edges[(source, target)]["origin"], "text_match")
            self.assertEqual(edges[(source, target)]["confidence"], "inferred")

    def test_declared_edges_keep_their_label_and_origin_when_documents_also_link_them(self):
        operation = self.root / "operations" / "review.md"
        operation.write_text(
            "---\nuses:\n  objects: [asset]\n---\n" + operation.read_text(encoding="utf-8"),
            encoding="utf-8",
        )
        declared = {
            "source": "operation:review",
            "target": "object:asset",
            "type": "uses_object",
            "label": "审核依据",
            "confidence": "explicit",
            "origin": "ontology_definition",
        }
        (self.root / "graph").mkdir()
        (self.root / "graph" / "edges.json").write_text(json.dumps([declared]), encoding="utf-8")

        graph = build_ontology_graph(ontology=self.ontology, ontology_dir=self.root)
        actual = next(edge for edge in graph["edges"] if edge["type"] == "uses_object")
        self.assertEqual(actual, declared)

    def test_legacy_edges_without_provenance_do_not_gain_a_declared_business_meaning(self):
        legacy = {
            "source": "operation:review", "target": "object:asset", "type": "mentions", "confidence": "inferred",
        }
        (self.root / "graph").mkdir()
        (self.root / "graph" / "edges.json").write_text(json.dumps([legacy]), encoding="utf-8")

        graph = build_ontology_graph(ontology=self.ontology, ontology_dir=self.root)
        actual = next(edge for edge in graph["edges"] if edge["type"] == "mentions")
        self.assertEqual(actual["origin"], "")
        self.assertEqual(actual["confidence"], "inferred")

    def test_use_and_uses_declarations_create_explicit_object_dependencies(self):
        declarations = [
            "uses:\n  objects: [asset]\n",
            "use:\n  objects: [asset]\n",
            "use: asset\n",
            "uses: [asset]\n",
            'uses:\n  objects: [asset, "object:asset", "[[object:asset]]", missing]\n',
        ]
        for declaration in declarations:
            with self.subTest(declaration=declaration):
                (self.root / "operations" / "review.md").write_text(
                    "---\n" + declaration + "---\n# Synthetic review\nasset is used; see [[asset]].\n",
                    encoding="utf-8",
                )
                graph = build_ontology_graph(ontology=self.ontology, ontology_dir=self.root)
                edges = [edge for edge in graph["edges"] if edge["source"] == "operation:review"]
                self.assertEqual(edges, [{
                    "source": "operation:review",
                    "target": "object:asset",
                    "type": "uses_object",
                    "label": "uses_object",
                    "confidence": "explicit",
                    "origin": "ontology_definition",
                }])

    def test_use_declarations_replace_legacy_document_associations_without_losing_other_relations(self):
        (self.root / "operations" / "review.md").write_text(
            "---\nuses:\n  objects: [asset]\n---\n# Synthetic review\nSee [[asset]] and request.\n",
            encoding="utf-8",
        )
        legacy = [
            {"source": "operation:review", "target": "object:asset", "type": "mentions", "confidence": "inferred"},
            {
                "source": "operation:review", "target": "object:asset", "type": "uses_object",
                "label": "uses", "confidence": "explicit", "origin": "document_link",
            },
            {"source": "operation:review", "target": "object:asset", "type": "review_basis", "label": "审核依据"},
        ]
        (self.root / "graph").mkdir()
        (self.root / "graph" / "edges.json").write_text(json.dumps(legacy), encoding="utf-8")

        graph = build_ontology_graph(ontology=self.ontology, ontology_dir=self.root)
        edges = [edge for edge in graph["edges"] if edge["source"] == "operation:review"]
        asset_edges = [edge for edge in edges if edge["target"] == "object:asset"]
        self.assertEqual({edge["type"] for edge in asset_edges}, {"uses_object", "review_basis"})
        dependency = next(edge for edge in asset_edges if edge["type"] == "uses_object")
        self.assertEqual(dependency["origin"], "ontology_definition")
        self.assertEqual(dependency["label"], "uses_object")
        self.assertTrue(any(edge["target"] == "object:request" and edge["origin"] == "text_match" for edge in edges))

    def test_non_object_metadata_is_not_treated_as_an_object_dependency_or_body_text(self):
        (self.root / "operations" / "review.md").write_text(
            "---\nuses:\n  objects: []\n  rules: [asset]\n  metrics: [request]\n---\n# Synthetic review\n",
            encoding="utf-8",
        )
        graph = build_ontology_graph(ontology=self.ontology, ontology_dir=self.root)
        self.assertFalse(any(edge["source"] == "operation:review" for edge in graph["edges"]))
