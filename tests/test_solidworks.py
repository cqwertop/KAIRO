"""Tests for the SOLIDWORKS helper with a fake SOLIDWORKS (the real one was tested by hand: see CHANGELOG)."""
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import solidworks as sw  # noqa: E402


class FakeDim:
    def __init__(self, full, value):
        self.FullName, self.SystemValue = full, value

    def GetType(self):
        return 0  # linear


class FakeDisplayDim:
    def __init__(self, dim):
        self.dim = dim

    def GetDimension2(self, i):
        return self.dim


class FakeFeature:
    def __init__(self, name, kind, dims=(), nxt=None):
        self.Name, self.kind, self.nxt = name, kind, nxt
        self.dds = [FakeDisplayDim(FakeDim(f, v)) for f, v in dims]
        self.suppressed = False

    def GetTypeName2(self):
        return self.kind

    def GetNextFeature(self):
        return self.nxt

    def GetFirstSubFeature(self):
        return None

    def GetFirstDisplayDimension(self):
        return self.dds[0] if self.dds else None

    def GetNextDisplayDimension(self, dd):
        i = self.dds.index(dd) + 1
        return self.dds[i] if i < len(self.dds) else None

    def IsSuppressed(self):
        return self.suppressed


class FakeDoc:
    def __init__(self):
        ext2 = FakeFeature("Boss-Extrude2", "Extrusion", [("D1@Boss-Extrude2@Part1.Part", 0.04)])
        sk2 = FakeFeature("Sketch2", "ProfileFeature", [("D1@Sketch2@Part1.Part", 0.012)], ext2)
        ext1 = FakeFeature("Boss-Extrude1", "Extrusion", [("D1@Boss-Extrude1@Part1.Part", 0.01)], sk2)
        sk1 = FakeFeature("Sketch1", "ProfileFeature",
                          [("D1@Sketch1@Part1.Part", 0.05), ("D2@Sketch1@Part1.Part", 0.03)], ext1)
        folder = FakeFeature("Sensors", "SensorFolder", nxt=sk1)
        self.first = folder
        self.params = {}
        for f in (sk1, ext1, sk2, ext2):
            for dd in f.dds:
                self.params["@".join(dd.dim.FullName.split("@")[:2])] = dd.dim
        self.rebuilt = 0

    def FirstFeature(self):
        return self.first

    def Parameter(self, name):
        return self.params.get(name)

    def EditRebuild3(self):
        self.rebuilt += 1

    def ViewZoomtofit2(self):
        pass


class ReadingTests(unittest.TestCase):
    def test_features_skip_folders(self):
        names = [f.Name for f in sw.features(FakeDoc())]
        self.assertEqual(names, ["Sketch1", "Boss-Extrude1", "Sketch2", "Boss-Extrude2"])

    def test_dimensions_use_short_names(self):
        dims = sw.dimensions(FakeDoc())
        self.assertEqual([d[0] for d in dims],
                         ["D1@Sketch1", "D2@Sketch1", "D1@Boss-Extrude1", "D1@Sketch2", "D1@Boss-Extrude2"])
        self.assertEqual(sw.mm(dims[0][1]), "50 mm")
        self.assertEqual(sw.mm(0.0125), "12.5 mm")

    def test_find_dimension_by_name_or_feature(self):
        doc = FakeDoc()
        self.assertEqual(sw.find_dimension(doc, "D1@Boss-Extrude1")[0], "D1@Boss-Extrude1")
        self.assertEqual(sw.find_dimension(doc, "boss-extrude2")[0], "D1@Boss-Extrude2")
        with self.assertRaises(LookupError) as several:
            sw.find_dimension(doc, "Sketch1")
        self.assertIn("D2@Sketch1", str(several.exception))
        with self.assertRaises(LookupError):
            sw.find_dimension(doc, "Fillet9")


class ToolTests(unittest.TestCase):
    def run_tool(self, tool, doc, **args):
        app = mock.Mock(ActiveDoc=doc)
        with mock.patch.object(sw, "IS_WINDOWS", True), mock.patch.object(sw, "app", return_value=app):
            return tool.call(args)

    def test_set_dimension_converts_mm_and_rebuilds(self):
        doc = FakeDoc()
        out = self.run_tool(sw.solidworks_set_dimension, doc, dimension="Boss-Extrude1", value_mm=15)
        self.assertAlmostEqual(doc.params["D1@Boss-Extrude1"].SystemValue, 0.015)
        self.assertEqual(doc.rebuilt, 1)
        self.assertIn("from 10 mm to 15", out)

    def test_not_running_and_no_document(self):
        with mock.patch.object(sw, "IS_WINDOWS", True), mock.patch.object(sw, "app", side_effect=sw.NotRunning):
            self.assertIn("isn't running", sw.solidworks_info.call({"what": "features"}))
        self.assertIn("No document", self.run_tool(sw.solidworks_info, None, what="features"))

    def test_make_checks_sizes_first(self):
        with mock.patch.object(sw, "IS_WINDOWS", True), mock.patch.object(sw, "app") as app:
            self.assertIn("Give the sizes", sw.solidworks_make.call({"shape": "box", "width_mm": 10}))
            self.assertIn("Shapes", sw.solidworks_make.call({"shape": "sphere", "diameter_mm": 10, "depth_mm": 1}))
            app.assert_not_called()

    def test_unknown_export_format(self):
        with self.assertRaises(LookupError):
            sw.export(mock.Mock(), "docx")

    def test_close_asks_before_losing_changes(self):
        doc = mock.Mock()
        doc.GetSaveFlag.return_value = True
        doc.GetTitle.return_value = "Bracket.SLDPRT"
        out = self.run_tool(sw.solidworks_command, doc, action="close")
        self.assertIn("unsaved changes", out)


if __name__ == "__main__":
    unittest.main()
