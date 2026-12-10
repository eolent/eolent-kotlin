"""Changes a generated application for the hub's integrations categories (tools/cli/check-conformance.sh); the deviations
from what `eolent` writes are these, and only these:
  - the Widgets use case gets create(outbox, body), so the incoming endpoint's change commits in its own unit of work,
    and every create publishes widgets.widget.created (subject: the widget's id), the event the webhooks category
    subscribes to (a generated entity publishes its audit entries only);
  - the module's manifest declares that event, the five conformance jobs, their permissions and two secret settings;
  - the host installs eolent-webhooks.
It runs once on a freshly generated application (a second run would add the manifest entries twice).
usage: patch-widgets.py <application folder>"""
import json, pathlib, re, sys

app = pathlib.Path(sys.argv[1])
package = json.loads((app / "eolent.json").read_text())["package"]
path = package.replace(".", "/")

use_case = app / f"modules/widgets/widgets-application/src/main/kotlin/{path}/widgets/application/Widgets.kt"
text = use_case.read_text()
head = "    fun create(body: Map<String, Any?>): Widget {"
assert head in text, "the generated create changed"
text = text.replace(
    head,
    "    fun create(body: Map<String, Any?>): Widget = unitOfWork.run { outbox -> create(outbox, body) }\n\n"
    "    fun create(\n        outbox: com.eolentislabs.eolent.kernel.outbox.Outbox,\n        body: Map<String, Any?>,\n    ): Widget {",
    1,
)
start = text.index("fun create(\n")
run = text.index("return unitOfWork.run { outbox ->", start)
text = text[:run] + "return run {" + text[run + len("return unitOfWork.run { outbox ->"):]
record = re.compile(r"(\n(\s+)audit\.recordChange\(outbox, MODULE, ENTITY, AuditKind\.CREATE, created\.id\.toString\(\).*\n)")
text = record.sub(
    lambda m: m.group(1)
    + f'{m.group(2)}outbox.publish("widgets.widget.created", mapOf("id" to created.id.toString()), created.id.toString())\n',
    text,
    count=1,
)
assert "widgets.widget.created" in text, "the generated create's audit line changed"
use_case.write_text(text)

manifest_path = app / "modules/widgets/widgets-api/src/main/resources/META-INF/eolent/modules/widgets/module.json"
manifest = json.loads(manifest_path.read_text())
manifest.setdefault("events", []).append({"name": "widgets.widget.created", "direction": "publishes", "entity": "Widget"})
run_permission = {"runPermission": "Widgets.Jobs.Run", "tenancy": "perTenant"}
manifest["jobs"] = [
    {"name": "Widgets.Jobs.Touch", **run_permission},
    {"name": "Widgets.Jobs.Slow", **run_permission},
    {"name": "Widgets.Jobs.Fail", **run_permission, "timeout": "PT30S", "retry": {"maxAttempts": 3, "backoff": "PT1S"}},
    {"name": "Widgets.Jobs.Restricted", "tenancy": "perTenant", "runPermission": "Widgets.Jobs.Admin"},
    {"name": "Widgets.Jobs.HostTouch", "tenancy": "host", "runPermission": "Widgets.HostJobs.Run"},
]
manifest["permissions"] += [
    {"name": "Widgets.Jobs", "displayName": "Conformance jobs"},
    {"name": "Widgets.Jobs.Run", "parent": "Widgets.Jobs"},
    {"name": "Widgets.Jobs.Admin", "parent": "Widgets.Jobs"},
    {"name": "Widgets.HostJobs", "scope": "host"},
    {"name": "Widgets.HostJobs.Run", "parent": "Widgets.HostJobs", "scope": "host"},
]
manifest.setdefault("settings", []).extend([
    {"name": "Widgets.Register.ApiKey", "valueType": "secret", "scope": "tenant", "description": "A tenant secret of the secretSettings category."},
    {"name": "Widgets.Hooks.Secret", "valueType": "secret", "scope": "tenant", "description": "The incoming webhook's whsec_ secret."},
])
manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")

catalog = app / "gradle/libs.versions.toml"
lines = catalog.read_text()
settings_line = next((l for l in lines.splitlines() if l.startswith("eolent-settings = ")), None)
assert settings_line, "the generated libs.versions.toml has no eolent-settings entry"
catalog.write_text(lines.replace(settings_line, settings_line + "\n" + settings_line.replace("eolent-settings", "eolent-webhooks"), 1))
build = app / "build.gradle.kts"
anchor = "    implementation(libs.eolent.settings)\n"
assert anchor in build.read_text(), "the generated build.gradle.kts has no eolent-settings dependency"
build.write_text(build.read_text().replace(anchor, anchor + "    implementation(libs.eolent.webhooks)\n", 1))

(app / f"src/main/kotlin/{path}/Conformance.kt").write_text(
    (pathlib.Path(__file__).parent / "Conformance.kt.in").read_text().replace("@PACKAGE@", package)
)
