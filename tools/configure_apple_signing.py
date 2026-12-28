"""Configure fg1nc/syncr signing from an administrator's terminal, without printing keys."""
import argparse
import base64
import getpass
import json
from pathlib import Path
import subprocess
import sys

REPO = "fg1nc/syncr"
ENV = "apple-signing"
API = f"repos/{REPO}/environments"
RULES = {("branch", "main"), ("tag", "v*")}


def api(path, *args):
    return json.loads(subprocess.check_output(["gh", "api", "--hostname", "github.com", path, *args]))


def protect():
    environments = api(API + "?per_page=100")
    if environments["total_count"] > len(environments["environments"]):
        sys.exit("Review the environment list manually.")
    url = f"{API}/{ENV}"
    if not any(item["name"] == ENV for item in environments["environments"]):
        api(url, "-X", "PUT", "-F", "deployment_branch_policy[protected_branches]=false",
            "-F", "deployment_branch_policy[custom_branch_policies]=true")
    if not (api(url).get("deployment_branch_policy") or {}).get("custom_branch_policies"):
        sys.exit("Select Deployment branches and tags > Selected branches and tags first.")

    def rules():
        data = api(url + "/deployment-branch-policies?per_page=100")
        if data["total_count"] != len(data["branch_policies"]):
            sys.exit("Review all deployment policies manually.")
        return {(r["type"], r["name"]) for r in data["branch_policies"]}

    existing = rules()
    if existing - RULES:
        sys.exit("Unexpected deployment policy. No secrets uploaded.")
    for kind, name in sorted(RULES - existing):
        api(url + "/deployment-branch-policies", "-X", "POST", "-f", "name=" + name, "-f", "type=" + kind)
    if rules() != RULES:
        sys.exit("Could not verify deployment policies.")
    print("Verified apple-signing for main and v* tags on github.com/fg1nc/syncr.")


def configure(p12, p8):
    if not sys.stdin.isatty():
        sys.exit("Run interactively in a private terminal.")
    if p12.suffix.lower() != ".p12" or p8.suffix.lower() != ".p8":
        sys.exit("Expected a .p12 certificate and a .p8 team API key.")
    values = {"APPLE_CERTIFICATE_P12_BASE64": base64.b64encode(p12.read_bytes()),
              "APPLE_API_KEY_P8_BASE64": base64.b64encode(p8.read_bytes()),
              "APPLE_CERTIFICATE_PASSWORD": getpass.getpass("P12 export password: ").encode(),
              "APPLE_API_KEY_ID": input("App Store Connect Key ID: ").strip().encode(),
              "APPLE_API_ISSUER_ID": input("Issuer ID: ").strip().encode()}
    if not all(values.values()):
        sys.exit("All fields are required.")
    repo = ["--repo", "github.com/" + REPO]
    for name, value in values.items():
        subprocess.run(["gh", "secret", "set", name, "--env", ENV, *repo], input=value, check=True)
    subprocess.run(["gh", "variable", "set", "SYNCR_APPLE_SIGNING", "--body", "true", *repo], check=True)
    print("Hosted Apple signing configured.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--p12", type=Path)
    parser.add_argument("--p8", type=Path)
    args = parser.parse_args()
    if bool(args.p12) != bool(args.p8):
        parser.error("Supply both files or neither.")
    protect()
    if args.p12:
        configure(args.p12, args.p8)
