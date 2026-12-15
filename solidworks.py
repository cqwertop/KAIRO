"""SOLIDWORKS helper: KAIRO drives SOLIDWORKS through its official automation (COM) API.

It can start SOLIDWORKS, make new parts, assemblies and drawings, build simple blocks and cylinders, read the
feature tree, dimensions and mass, change dimensions, suppress features, change the view, save, export (STL, STEP,
PDF...), and send a part to Bambu Studio for 3D printing.

Units: SOLIDWORKS works in metres internally; everything KAIRO says and takes is in millimetres.
COM objects belong to the thread that made them, and KAIRO calls tools from several threads, so every call connects
afresh (it's quick) instead of keeping objects around.
"""
from __future__ import annotations

import logging
import os
import re
import subprocess
import sys
import time
from pathlib import Path

from anthropic import beta_tool

log = logging.getLogger("kairo.solidworks")
IS_WINDOWS = sys.platform == "win32"

# swconst values used here (from swconst.tlb)
DOC_PART, DOC_ASSEMBLY, DOC_DRAWING = 1, 2, 3
TEMPLATE_PREF = {"part": 8, "assembly": 9, "drawing": 10}  # swDefaultTemplatePart / Assembly / Drawing
INPUT_DIM_ON_CREATE = 10  # swInputDimValOnCreate: the "type a value" box that pops up when dimensioning
DOC_NAMES = {DOC_PART: "part", DOC_ASSEMBLY: "assembly", DOC_DRAWING: "drawing"}
VIEWS = {"front": "*Front", "back": "*Back", "left": "*Left", "right": "*Right", "top": "*Top", "bottom": "*Bottom",
         "isometric": "*Isometric", "iso": "*Isometric", "trimetric": "*Trimetric", "dimetric": "*Dimetric",
         "normal": "*Normal To", "normal to": "*Normal To"}
EXPORTS = {"stl": ".stl", "step": ".step", "stp": ".step", "iges": ".igs", "igs": ".igs", "pdf": ".pdf",
           "dxf": ".dxf", "dwg": ".dwg", "3mf": ".3mf", "parasolid": ".x_t", "x_t": ".x_t", "png": ".png",
           "jpg": ".jpg", "edrawings": ".eprt"}
PLANES = {"front": "Front Plane", "top": "Top Plane", "right": "Right Plane"}
# Folders and helpers in the feature tree that aren't real features.
HIDDEN_TYPES = {"HistoryFolder", "SensorFolder", "DocsFolder", "DetailCabinet", "SurfaceBodyFolder",
                "SolidBodyFolder", "EnvFolder", "InkMarkupFolder", "EqnFolder", "FavoriteFolder",
                "SelectionSetFolder", "CommentsFolder", "MaterialFolder", "OriginProfileFeature",
                "MateReferenceGroupFolder", "ProfileCenter", "BlockFolder", "LiveSectionFolder", "MeshBodyFolder",
                "GraphicsBodyFolder", "AnnotationViewFolder", "DisplayStateFolder"}


class NotRunning(Exception):
    pass


# SOLIDWORKS API methods. Through late-bound COM a method with no arguments can look like a property, and which way
# it goes differs between objects - so every object is wrapped and these names are always called as methods.
METHODS = (
    "GetTitle", "GetType", "GetPathName", "GetSaveFlag", "GetDocuments", "RevisionNumber", "FirstFeature",
    "GetNextFeature", "GetTypeName2", "IsSuppressed", "GetFirstDisplayDimension", "GetNextDisplayDimension",
    "GetDimension2", "GetFirstSubFeature", "GetNextSubFeature", "CreateMassProperty", "EditRebuild3",
    "ForceRebuild3", "ViewZoomtofit2", "ShowNamedView2", "Parameter", "ClearSelection2", "GetStartPoint2",
    "GetEndPoint2", "InsertSketch", "Select2", "Select4", "SetSuppression2", "GetUserPreferenceStringValue",
    "GetUserPreferenceToggle", "SetUserPreferenceToggle", "NewDocument", "OpenDoc6", "CloseDoc", "Save3",
    "SaveAs3", "SelectByID2", "CreateCircleByRadius", "CreateCenterRectangle", "FeatureExtrusion3",
    "AddDimension2", "GetName",
)


class Sw:
    """A SOLIDWORKS object where METHODS are always methods and results are wrapped too."""

    def __init__(self, obj):
        object.__setattr__(self, "_o", obj)

    def __getattr__(self, name):
        if name in METHODS:
            self._o._FlagAsMethod(name)  # raises AttributeError-like com_error if the object has no such member
            method = getattr(self._o, name)
            return lambda *args: wrap(method(*args))
        return wrap(getattr(self._o, name))

    def __setattr__(self, name, value):
        setattr(self._o, name, value)


def wrap(value):
    _, wc = _com()
    if isinstance(value, wc.CDispatch):
        return Sw(value)
    if isinstance(value, (tuple, list)):
        return [wrap(v) for v in value]
    return value


def _com():
    import pythoncom
    import win32com.client

    pythoncom.CoInitialize()
    return pythoncom, win32com.client


def _null():
    pythoncom, wc = _com()
    return wc.VARIANT(pythoncom.VT_DISPATCH, None)


def _byref_int():
    pythoncom, wc = _com()
    return wc.VARIANT(pythoncom.VT_BYREF | pythoncom.VT_I4, 0)


def app():
    """The running SOLIDWORKS, or NotRunning (never starts a hidden copy)."""
    _, wc = _com()
    try:
        return Sw(wc.GetActiveObject("SldWorks.Application"))
    except Exception as exc:  # noqa: BLE001 - not running
        raise NotRunning from exc


def active_doc(sw):
    doc = sw.ActiveDoc
    if doc is None:
        raise LookupError("No document is open in SOLIDWORKS. Open one or make a new part first.")
    return doc


def solidworks_exe() -> str | None:
    import winreg

    try:
        clsid = winreg.QueryValue(winreg.HKEY_CLASSES_ROOT, r"SldWorks.Application\CLSID")
        server = winreg.QueryValue(winreg.HKEY_CLASSES_ROOT, rf"CLSID\{clsid}\LocalServer32")
        return server.strip().strip('"').split('"')[0].split(" /")[0]
    except OSError:
        return None


def bambu_exe() -> str | None:
    for base in (os.environ.get("ProgramFiles", r"C:\Program Files"), os.environ.get("ProgramFiles(x86)", "")):
        exe = Path(base) / "Bambu Studio" / "bambu-studio.exe"
        if base and exe.exists():
            return str(exe)
    return None


def mm(metres: float) -> str:
    return f"{metres * 1000:.3f}".rstrip("0").rstrip(".") + " mm"


def _run(fn) -> str:
    if not IS_WINDOWS:
        return "SOLIDWORKS only runs on Windows."
    try:
        return fn()
    except NotRunning:
        return "SOLIDWORKS isn't running. Start it with solidworks_command action='start' (it takes about a minute)."
    except LookupError as exc:
        return str(exc)
    except ImportError:
        return "SOLIDWORKS control isn't available in this copy of KAIRO."
    except Exception as exc:  # noqa: BLE001 - COM errors: report briefly
        log.warning("SOLIDWORKS: %r", exc)
        return f"SOLIDWORKS error: {str(exc)[:200]}"


# --------------------------------------------------------------------------- reading the model

def features(doc) -> list:
    out, feat = [], doc.FirstFeature()
    while feat is not None:
        if feat.GetTypeName2() not in HIDDEN_TYPES:
            out.append(feat)
        feat = feat.GetNextFeature()
    return out


def dimensions(doc) -> list[tuple[str, float, str]]:
    """(name to use with set_dimension, value in metres, feature) for every dimension in the model."""
    out = []
    for feat in features(doc):
        for f in [feat] + _sub_features(feat):
            dd = f.GetFirstDisplayDimension()
            while dd is not None:
                dim = dd.GetDimension2(0)
                full = dim.FullName  # e.g. D1@Boss-Extrude1@Part1.Part
                short = "@".join(full.split("@")[:2])
                out.append((short, dim.SystemValue, f.Name))
                dd = f.GetNextDisplayDimension(dd)
    seen, unique = set(), []
    for item in out:
        if item[0] not in seen:
            seen.add(item[0])
            unique.append(item)
    return unique


def _sub_features(feat) -> list:
    subs, sub = [], feat.GetFirstSubFeature()
    while sub is not None:
        subs.append(sub)
        sub = sub.GetNextSubFeature()
    return subs


@beta_tool
def solidworks_info(what: str = "summary") -> str:
    """Look at what's open in SOLIDWORKS.

    Args:
        what: "summary" (open documents and the active one), "features" (the feature tree), "dimensions" (every
            dimension with its name, for solidworks_set_dimension), or "mass" (mass, volume, surface area, material).
    """
    def go():
        sw = app()
        if what == "summary":
            docs = list(sw.GetDocuments() or [])
            if not docs:
                return f"SOLIDWORKS {sw.RevisionNumber()} is running with nothing open."
            active = sw.ActiveDoc
            lines = []
            for d in docs:
                kind = DOC_NAMES.get(d.GetType(), "document")
                flags = (" (active)" if active is not None and d.GetTitle() == active.GetTitle() else "") + \
                        (" - unsaved changes" if d.GetSaveFlag() else "")
                lines.append(f"{d.GetTitle()} - {kind}{flags}{' - ' + d.GetPathName() if d.GetPathName() else ' - never saved'}")
            return "Open in SOLIDWORKS:\n" + "\n".join(lines)
        doc = active_doc(sw)
        if what == "features":
            lines = [f"{f.Name} ({f.GetTypeName2()}){' - suppressed' if f.IsSuppressed() else ''}" for f in features(doc)]
            return f"Features in {doc.GetTitle()}:\n" + "\n".join(lines)
        if what == "dimensions":
            dims = dimensions(doc)
            if not dims:
                return f"{doc.GetTitle()} has no dimensions."
            return f"Dimensions in {doc.GetTitle()}:\n" + "\n".join(f"{n} = {mm(v)} (in {feat})" for n, v, feat in dims)
        if what == "mass":
            if doc.GetType() == DOC_DRAWING:
                return "Mass properties need a part or assembly, not a drawing."
            mp = doc.Extension.CreateMassProperty()
            material = ""
            if doc.GetType() == DOC_PART:
                material = (doc.MaterialIdName or "").split("|")[1:2]
                material = material[0] if material and material[0] else "no material set (SOLIDWORKS assumes 1000 kg/m3)"
            return (f"{doc.GetTitle()}: mass {mp.Mass * 1000:.1f} g, volume {mp.Volume * 1e9:.0f} mm3, "
                    f"surface area {mp.SurfaceArea * 1e6:.0f} mm2" + (f", material {material}" if material else ""))
        return "Ask for summary, features, dimensions or mass."
    return _run(go)


# --------------------------------------------------------------------------- doing things

def export(doc, fmt: str, folder: Path | None = None) -> Path:
    ext = EXPORTS.get(fmt.lower().strip(". "))
    if ext is None:
        raise LookupError(f"Can't export to {fmt}. Formats: STL, STEP, IGES, PDF, DXF, DWG, 3MF, Parasolid, PNG.")
    source = doc.GetPathName()
    base = Path(source).with_suffix("") if source else (folder or Path.home() / "Documents" / "KAIRO") / doc.GetTitle().split(".")[0]
    base.parent.mkdir(parents=True, exist_ok=True)
    out = base.with_suffix(ext)
    err, warn = _byref_int(), _byref_int()
    ok = doc.Extension.SaveAs3(str(out), 0, 1 | 2, _null(), _null(), err, warn)  # silent + copy (keeps the part open)
    if not ok or not out.exists():
        raise RuntimeError(f"export failed (error code {err.value})")
    return out


@beta_tool
def solidworks_command(action: str, value: str = "", confirmed: bool = False) -> str:
    """Control SOLIDWORKS.

    Args:
        action: One of:
            "start" - open SOLIDWORKS;
            "new_part", "new_assembly", "new_drawing";
            "open" - open a file (value = full path, use find_files to get it);
            "save" - save the active document (if it was never saved, value = a name for it);
            "rebuild" - rebuild the model;
            "zoom_fit";
            "view" - value = front, back, left, right, top, bottom, isometric, trimetric, dimetric or normal to;
            "export" - value = stl, step, iges, pdf, dxf, dwg, 3mf, parasolid or png (saved next to the part);
            "print_3d" - export an STL and open it in Bambu Studio to slice and print;
            "close" - close the active document (unsaved changes need the user's OK: confirmed=true).
        value: The path, view or format for actions that need one.
        confirmed: For close: True once the user agreed to lose unsaved changes.
    """
    act = action.lower().strip()

    def go():
        if act == "start":
            try:
                app()
                return "SOLIDWORKS is already running."
            except NotRunning:
                pass
            exe = solidworks_exe()
            if not exe or not Path(exe).exists():
                return "SOLIDWORKS isn't installed."
            subprocess.Popen([exe])
            for _ in range(90):
                time.sleep(2)
                try:
                    sw = app()
                    sw.Visible = True
                    return "SOLIDWORKS is open."
                except NotRunning:
                    continue
            return "SOLIDWORKS is still starting - it can take a while."
        sw = app()
        sw.Visible = True
        if act in ("new_part", "new_assembly", "new_drawing"):
            kind = act.split("_")[1]
            template = sw.GetUserPreferenceStringValue(TEMPLATE_PREF[kind])
            doc = sw.NewDocument(template, 0, 0.2794, 0.2159)  # swDwgPaperAsize, used only by drawings
            if doc is None:
                return f"Couldn't make a new {kind} (template: {template})."
            return f"New {kind} {doc.GetTitle()} is open."
        if act == "open":
            path = Path(value.strip().strip('"'))
            kinds = {".sldprt": DOC_PART, ".sldasm": DOC_ASSEMBLY, ".slddrw": DOC_DRAWING}
            if path.suffix.lower() not in kinds or not path.exists():
                return f"That isn't a SOLIDWORKS file that exists: {path}"
            err, warn = _byref_int(), _byref_int()
            doc = sw.OpenDoc6(str(path), kinds[path.suffix.lower()], 1, "", err, warn)  # silent
            return f"Opened {path.name}." if doc is not None else f"Couldn't open {path.name} (error {err.value})."
        doc = active_doc(sw)
        if act == "save":
            if not doc.GetPathName():
                name = re.sub(r'[<>:"/\\|?*]', "", value).strip()
                if not name:
                    return "It has never been saved. What should it be called? (Call save again with value = the name.)"
                ext = {DOC_PART: ".SLDPRT", DOC_ASSEMBLY: ".SLDASM", DOC_DRAWING: ".SLDDRW"}[doc.GetType()]
                folder = Path.home() / "Documents" / "KAIRO"
                folder.mkdir(parents=True, exist_ok=True)
                target = folder / (Path(name).stem + ext)
                if target.exists():
                    return f"{target.name} already exists in Documents\\KAIRO - pick another name."
                err, warn = _byref_int(), _byref_int()
                ok = doc.Extension.SaveAs3(str(target), 0, 1, _null(), _null(), err, warn)
                return f"Saved as {target.name} in Documents\\KAIRO." if ok else f"Save failed (error {err.value})."
            err, warn = _byref_int(), _byref_int()
            ok = doc.Save3(1, err, warn)
            return f"Saved {doc.GetTitle()}." if ok else f"Save failed (error {err.value})."
        if act == "rebuild":
            doc.ForceRebuild3(False)
            return "Rebuilt."
        if act == "zoom_fit":
            doc.ViewZoomtofit2()
            return "Zoomed to fit."
        if act == "view":
            name = VIEWS.get(value.lower().strip().removesuffix(" view"))
            if name is None:
                return "Views: front, back, left, right, top, bottom, isometric, trimetric, dimetric, normal to."
            doc.ShowNamedView2(name, -1)
            doc.ViewZoomtofit2()
            return f"{value.capitalize()} view."
        if act == "export":
            out = export(doc, value or "stl")
            return f"Exported {out.name} to {out.parent}."
        if act == "print_3d":
            if doc.GetType() != DOC_PART and doc.GetType() != DOC_ASSEMBLY:
                return "Open the part (or assembly) to print first."
            out = export(doc, "stl")
            exe = bambu_exe()
            if exe is None:
                return f"Exported {out.name} to {out.parent}, but Bambu Studio isn't installed to slice it."
            subprocess.Popen([exe, str(out)])
            return f"Exported {out.name} and opened it in Bambu Studio to slice and print."
        if act == "close":
            if doc.GetSaveFlag() and not confirmed:
                return f"{doc.GetTitle()} has unsaved changes. Ask the user: save first, or close and lose them?"
            title = doc.GetTitle()
            sw.CloseDoc(title)
            return f"Closed {title}."
        return f"Unknown action {action}."
    return _run(go)


def find_dimension(doc, name: str):
    """A dimension by its full name ("D1@Boss-Extrude1"), or by a feature name when that feature has exactly one."""
    param = doc.Parameter(name)
    if param is not None:
        return name, param
    want = name.lower().strip()
    dims = dimensions(doc)
    hits = [d for d in dims if d[0].lower() == want or d[0].lower().split("@")[0] == want]
    if not hits:
        hits = [d for d in dims if d[2].lower() == want or want in d[2].lower()]
    if len(hits) == 1:
        return hits[0][0], doc.Parameter(hits[0][0])
    if len(hits) > 1:
        raise LookupError("Several dimensions match - pick one: " + ", ".join(f"{n} ({mm(v)})" for n, v, _ in hits))
    raise LookupError(f"No dimension called {name}. Use solidworks_info what='dimensions' to see them.")


@beta_tool
def solidworks_set_dimension(dimension: str, value_mm: float) -> str:
    """Change a dimension in the active SOLIDWORKS part and rebuild, e.g. make the extrude 20 mm deep.

    Args:
        dimension: Its name from solidworks_info what='dimensions' (e.g. "D1@Boss-Extrude1"), or a feature name if
            that feature has only one dimension.
        value_mm: The new value in millimetres (degrees for angles).
    """
    def go():
        doc = active_doc(app())
        full, param = find_dimension(doc, dimension)
        old = param.SystemValue
        angle = param.GetType() == 1 if hasattr(param, "GetType") else False  # swDimensionParamTypeDoubleAngular
        param.SystemValue = (value_mm * 3.141592653589793 / 180) if angle else value_mm / 1000
        doc.EditRebuild3()
        doc.ViewZoomtofit2()
        was = f"{old * 180 / 3.141592653589793:.1f} degrees" if angle else mm(old)
        now = f"{value_mm} degrees" if angle else f"{value_mm} mm"
        return f"{full} changed from {was} to {now} and rebuilt."
    return _run(go)


@beta_tool
def solidworks_feature(feature: str, action: str) -> str:
    """Suppress, unsuppress or select a feature in the active SOLIDWORKS part (names from solidworks_info
    what='features', e.g. "Fillet1", "Boss-Extrude2").

    Args:
        feature: The feature's name.
        action: "suppress", "unsuppress" or "select".
    """
    def go():
        doc = active_doc(app())
        match = [f for f in features(doc) if f.Name.lower() == feature.lower().strip()]
        if not match:
            return f"No feature called {feature}."
        feat = match[0]
        if action == "select":
            feat.Select2(False, -1)
            return f"Selected {feat.Name}."
        if action in ("suppress", "unsuppress"):
            ok = feat.SetSuppression2(0 if action == "suppress" else 1, 1, _null())  # swThisConfiguration
            doc.EditRebuild3()
            return f"{action.capitalize()}ed {feat.Name}." if ok else f"Couldn't {action} {feat.Name}."
        return "Actions: suppress, unsuppress, select."
    return _run(go)


@beta_tool
def solidworks_make(shape: str, width_mm: float = 0, height_mm: float = 0, depth_mm: float = 0,
                    diameter_mm: float = 0, plane: str = "front") -> str:
    """Model a simple solid in SOLIDWORKS: a rectangular block or a cylinder, centred on the origin. It's added to
    the active part (or a new part if none is open), with dimensions you can change later.

    Args:
        shape: "box" or "cylinder".
        width_mm: Box width.
        height_mm: Box height.
        depth_mm: How far it's extruded (box thickness, cylinder length).
        diameter_mm: Cylinder diameter.
        plane: Sketch plane: "front", "top" or "right".
    """
    def go():
        kind = shape.lower().strip()
        if kind not in ("box", "cylinder", "block", "cube", "rod", "disc"):
            return "Shapes: box or cylinder."
        cyl = kind in ("cylinder", "rod", "disc")
        size_ok = depth_mm > 0 and (diameter_mm > 0 if cyl else width_mm > 0 and height_mm > 0)
        if not size_ok:
            return "Give the sizes: width, height and depth for a box; diameter and depth for a cylinder."
        sw = app()
        sw.Visible = True
        doc = sw.ActiveDoc
        if doc is None or doc.GetType() != DOC_PART:
            doc = sw.NewDocument(sw.GetUserPreferenceStringValue(TEMPLATE_PREF["part"]), 0, 0, 0)
        plane_name = PLANES.get(plane.lower().strip(), "Front Plane")
        if not doc.Extension.SelectByID2(plane_name, "PLANE", 0, 0, 0, False, 0, _null(), 0):
            return f"Couldn't find the {plane_name} (non-English SOLIDWORKS?)."
        popup = sw.GetUserPreferenceToggle(INPUT_DIM_ON_CREATE)
        sw.SetUserPreferenceToggle(INPUT_DIM_ON_CREATE, False)  # no "enter a value" box popping up mid-way
        try:
            sk = doc.SketchManager
            sk.InsertSketch(True)
            if cyl:
                r = diameter_mm / 2000
                circle = sk.CreateCircleByRadius(0, 0, 0, r)
                circle.Select4(False, _null())
                doc.AddDimension2(r * 1.4, r * 1.4, 0)
            else:
                w, h = width_mm / 2000, height_mm / 2000
                segs = sk.CreateCenterRectangle(0, 0, 0, w, h, 0)
                lines = [s for s in segs if s.GetType() == 0][:4]  # swSketchLINE
                horiz = [ln for ln in lines if abs(ln.GetStartPoint2().Y - ln.GetEndPoint2().Y) < 1e-9]
                vert = [ln for ln in lines if abs(ln.GetStartPoint2().X - ln.GetEndPoint2().X) < 1e-9]
                if horiz:
                    horiz[0].Select4(False, _null())
                    doc.AddDimension2(0, h + 0.01, 0)
                if vert:
                    vert[0].Select4(False, _null())
                    doc.AddDimension2(w + 0.01, 0, 0)
            sk.InsertSketch(True)  # leave the sketch
            sketch_name = [f.Name for f in features(doc) if f.GetTypeName2() == "ProfileFeature"][-1]
            doc.ClearSelection2(True)
            doc.Extension.SelectByID2(sketch_name, "SKETCH", 0, 0, 0, False, 0, _null(), 0)
            feat = doc.FeatureManager.FeatureExtrusion3(
                True, False, False, 0, 0, depth_mm / 1000, 0.01, False, False, False, False, 0, 0,
                False, False, False, False, True, True, True, 0, 0, False)
        except Exception:
            if doc.SketchManager.ActiveSketch is not None:
                doc.SketchManager.InsertSketch(True)  # don't leave the user stuck inside a half-made sketch
            raise
        finally:
            sw.SetUserPreferenceToggle(INPUT_DIM_ON_CREATE, popup)
        if feat is None:
            return "SOLIDWORKS couldn't make that extrusion."
        doc.ShowNamedView2("*Isometric", 7)
        doc.ViewZoomtofit2()
        size = f"{diameter_mm} mm diameter, {depth_mm} mm long" if cyl else f"{width_mm} by {height_mm} by {depth_mm} mm"
        return f"Made a {'cylinder' if cyl else 'box'} ({size}) as {feat.Name} in {doc.GetTitle()}."
    return _run(go)


TOOLS = [solidworks_info, solidworks_command, solidworks_set_dimension, solidworks_feature, solidworks_make]
