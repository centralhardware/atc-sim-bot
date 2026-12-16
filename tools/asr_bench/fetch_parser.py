#!/usr/bin/env python3
"""Fetch the sim's command parser from a published image: only the Jib application layers (dependencies, resources,
classes), not the base image or the pilot voices. No Docker, no Gradle: plain registry HTTP. Then compile Parse.java
against them. Usage: fetch_parser.py [tag]   (default: latest, i.e. what production runs)"""
import io, json, os, subprocess, sys, tarfile, urllib.request

REPO = "centralhardware/atc-sim-bot"
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, ".cache", "parser")
UA = {"User-Agent": "atc-sim/1.0"}


def get(url, token=None, accept=None):
    h = dict(UA)
    if token: h["Authorization"] = f"Bearer {token}"
    if accept: h["Accept"] = accept
    return urllib.request.urlopen(urllib.request.Request(url, headers=h)).read()


def main():
    tag = sys.argv[1] if len(sys.argv) > 1 else "latest"
    token = json.loads(get(f"https://ghcr.io/token?scope=repository:{REPO}:pull"))["token"]
    reg = f"https://ghcr.io/v2/{REPO}"
    m = json.loads(get(f"{reg}/manifests/{tag}", token, "application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json"))
    if "manifests" in m:  # an index: the amd64 image
        d = next(x["digest"] for x in m["manifests"] if x.get("platform", {}).get("architecture") == "amd64")
        m = json.loads(get(f"{reg}/manifests/{d}", token, "application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.manifest.v1+json"))
    cfg = json.loads(get(f"{reg}/blobs/{m['config']['digest']}", token))
    # history lines that made a layer, in layer order; Jib's own say so in created_by
    made = [h for h in cfg["history"] if not h.get("empty_layer")]
    os.makedirs(OUT, exist_ok=True)
    for layer, h in zip(m["layers"], made):
        what = h.get("created_by", "") + " " + h.get("comment", "")
        if "jib" not in what.lower() or "extra" in what.lower() or layer["size"] > 200_000_000:
            continue
        print(f"layer {layer['digest'][:19]} {layer['size'] / 1e6:.1f} MB  {h.get('comment', '')}")
        blob = get(f"{reg}/blobs/{layer['digest']}", token)
        with tarfile.open(fileobj=io.BytesIO(blob), mode="r:gz") as t:
            t.extractall(OUT, filter="data")
    app = os.path.join(OUT, "app")
    cp = os.pathsep.join([os.path.join(app, "classes"), os.path.join(app, "resources"), os.path.join(app, "libs", "*")])
    subprocess.check_call(["javac", "-cp", cp, "-d", os.path.join(OUT, "driver"), os.path.join(HERE, "Parse.java")])
    with open(os.path.join(OUT, "classpath"), "w") as f:
        f.write(cp + os.pathsep + os.path.join(OUT, "driver"))
    print("parser ready:", tag)


if __name__ == "__main__":
    main()
