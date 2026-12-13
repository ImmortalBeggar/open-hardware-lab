#!/usr/bin/env python3
"""Generate app/src/main/assets/delegate_catalog.json.

The catalog is deliberately data, not code: a device can fetch a newer copy from
the repository, and a contributor can add support for another architecture by
opening a pull request that only edits this file (plus, optionally, a hosted
pack).  Nothing here is redistributed by Ptilo: every artifact URL points at the
official vendor / Google Maven location and every file is pinned by SHA-256.
"""
import json
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[1]
OUT = ROOT / "app" / "src" / "main" / "assets" / "delegate_catalog.json"

GOOGLE_MAVEN = "https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert"
MAVEN_CENTRAL = "https://repo1.maven.org/maven2"
LITERT_JIT_ZIP = (
    "https://github.com/google-ai-edge/LiteRT/releases/download/"
    "v2.2.0/litert_npu_runtime_libraries_jit.zip"
)
LITERT_JIT_SHA = "d6d160104f110e690f1c9b0c54ab3855af1a12e405dcc6e644dd7e3e1955aac4"
LITERT_JIT_SIZE = 2865855

QNN_AAR_URL = f"{MAVEN_CENTRAL}/com/qualcomm/qti/qnn-runtime/2.53.0/qnn-runtime-2.53.0.aar"
QNN_AAR_SHA = "19145be81c2a0d9d067a8b9570dbda29686946757f482337cff25fd8126bccb7"
QNN_AAR_SIZE = 84395958
QNN_LICENSE = "Qualcomm AI Hub Model License"
QNN_LICENSE_URL = "https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf"
APACHE = "Apache-2.0"
APACHE_URL = "https://www.apache.org/licenses/LICENSE-2.0"


def open_pack(pid, title, short, vendor, platforms, artifact_id, sha, size, note):
    base = f"{artifact_id}-2.4.2.aar"
    return {
        "id": pid,
        "title": title,
        "short": short,
        "vendor": vendor,
        "abi": "arm64-v8a",
        "open": True,
        "auto": True,
        "htp": None,
        "platforms": platforms,
        "downloadMb": round(size / 1e6, 1),
        "installedMb": round(size / 1e6 * 1.15, 1),
        "license": APACHE,
        "licenseUrl": APACHE_URL,
        "notes": note,
        "artifacts": [
            {
                "name": base,
                "url": f"{GOOGLE_MAVEN}/{artifact_id}/2.4.2/{base}",
                "sha256": sha,
                "size": size,
                "license": APACHE,
                "licenseUrl": APACHE_URL,
                "include": ["jni/arm64-v8a/"],
            }
        ],
    }


def qualcomm_pack(htp, short, platforms, note):
    plugin_prefix = f"qualcomm_runtime_v{htp}/src/main/jni/arm64-v8a/"
    return {
        "id": f"qnn-v{htp}",
        "title": f"Qualcomm Hexagon HTP v{htp}",
        "short": short,
        "vendor": "qualcomm",
        "abi": "arm64-v8a",
        "open": False,
        "auto": False,
        "htp": htp,
        "platforms": platforms,
        "downloadMb": round((QNN_AAR_SIZE + LITERT_JIT_SIZE) / 1e6, 1),
        "installedMb": 118.0,
        "license": "Qualcomm AI Hub Model License (runtime) + Apache-2.0 (LiteRT plugin)",
        "licenseUrl": QNN_LICENSE_URL,
        "notes": note,
        "artifacts": [
            {
                "name": "litert_npu_runtime_libraries_jit.zip",
                "url": LITERT_JIT_ZIP,
                "sha256": LITERT_JIT_SHA,
                "size": LITERT_JIT_SIZE,
                "license": APACHE,
                "licenseUrl": APACHE_URL,
                "include": [
                    plugin_prefix + "libLiteRtCompilerPlugin_Qualcomm.so",
                    plugin_prefix + "libLiteRtDispatch_Qualcomm.so",
                ],
            },
            {
                "name": "qnn-runtime-2.53.0.aar",
                "url": QNN_AAR_URL,
                "sha256": QNN_AAR_SHA,
                "size": QNN_AAR_SIZE,
                "license": QNN_LICENSE,
                "licenseUrl": QNN_LICENSE_URL,
                "include": [
                    "jni/arm64-v8a/libQnnHtp.so",
                    "jni/arm64-v8a/libQnnHtpPrepare.so",
                    f"jni/arm64-v8a/libQnnHtpV{htp}Skel.so",
                    f"jni/arm64-v8a/libQnnHtpV{htp}Stub.so",
                    "jni/arm64-v8a/libQnnSystem.so",
                ],
            },
        ],
    }


packs = [
    open_pack(
        "mtk-npu",
        "MediaTek APU (Neuron / MVPU)",
        "Dimensity and Helio APUs",
        "mediatek",
        ["mt", "dimensity", "helio"],
        "litert-npu-runtime-mediatek",
        "d373fb28156ea65dc4d2952591299149c35d6e28a5c5efeff595795f27fb603c",
        232942,
        "Google's Apache-2.0 LiteRT dispatch + compiler plugin talks to MediaTek's "
        "system NPU adapters. Small enough to install automatically on Wi-Fi or mobile data.",
    ),
    open_pack(
        "google-tensor-npu",
        "Google Tensor NPU",
        "Pixel Tensor G-series",
        "google",
        ["tensor", "zuma", "zumapro", "laguna", "deepspace"],
        "litert-npu-runtime-google-tensor",
        "1e16a922c469a9af52866131bd6b218abcff7863960c72cd1f157d29702e40b2",
        689114,
        "Google's Apache-2.0 LiteRT dispatch + compiler plugin for the Tensor NPU. "
        "Uses the system driver; no proprietary blob is downloaded from Ptilo.",
    ),
]

qualcomm_rows = [
    (68, "Snapdragon 855 / 865 / 888 class", ["sm8150", "sm8250", "sm8350", "msm8998", "sdm845"]),
    (69, "Snapdragon 778G / 695 class", ["sm7325", "sm6375", "sm6225", "qcm6490"]),
    (73, "Snapdragon 8 Gen 1 / 8+ Gen 1", ["sm8450", "sm8475", "qcs8450"]),
    (75, "Snapdragon 8 Gen 2 / 7+ Gen 2", ["sm8550", "sm8550p", "qcs8550", "sm7475"]),
    (79, "Snapdragon 8 Gen 3 / 8s Gen 3", ["sm8650", "sm8650p", "sm8635"]),
    (81, "Snapdragon 8 Elite", ["sm8750", "sm8750p", "qcs8750"]),
    (85, "Snapdragon 8 Elite Gen 5", ["sm8850", "sm8850p"]),
]
for htp, short, platforms in qualcomm_rows:
    packs.append(
        qualcomm_pack(
            htp,
            short,
            platforms,
            "On-demand only: the QNN runtime is ~81 MB compressed and ~118 MB installed "
            "for this one HTP version. Downloaded from Qualcomm's official Maven repository; "
            "Ptilo does not mirror or redistribute it. Read the license before installing.",
        )
    )

catalog = {
    "version": 1,
    "updated": "2026-12-13",
    "minAppVersion": "0.21.0",
    "notes": [
        "Packs are installed into app-private storage and only used by LiteRT inference.",
        "Open packs are Apache-2.0 and may be installed automatically.",
        "Proprietary packs always need an explicit tap and a license acknowledgement.",
        "To donate support for another SoC, add a pack here and open a pull request.",
    ],
    "packs": packs,
}

OUT.parent.mkdir(parents=True, exist_ok=True)
text = json.dumps(catalog, indent=2) + "\n"
OUT.write_text(text)
# Root copy is what already-installed apps fetch to learn about new packs without
# waiting for an app release. Keep it byte-identical to the asset.
(ROOT / "delegate_catalog.json").write_text(text)
print(f"wrote {OUT} ({OUT.stat().st_size} bytes, {len(packs)} packs)")
