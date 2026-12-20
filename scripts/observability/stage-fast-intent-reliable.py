#!/usr/bin/env python3
"""Wire the bank-owned delivery adapter into a private fast-intent source copy."""

import argparse
from pathlib import Path
import shutil


def stage(repository: Path, carrier: Path) -> None:
    if carrier.exists():
        raise ValueError("fast carrier output must be new")
    if carrier.resolve().is_relative_to(repository / "demo"):
        raise ValueError("fast carrier output must stay outside repository sources")
    source = repository / "demo/mobile-bank-jiuwen-java"
    target = carrier / "upstream"
    for name in ("fast-intent-versatile-routing-demo", "versatile-controller-handoff-demo"):
        shutil.copytree(source / "upstream" / name, target / name,
                        ignore=shutil.ignore_patterns("target", ".git", ".env*", "*.local.*"))
    java = target / "fast-intent-versatile-routing-demo/src/main/java/com/openjiuwen/example/fastintent"
    app = java / "FastIntentVersatileDemoApplication.java"
    text = app.read_text(encoding="utf-8")
    changes = (
        ('        server.createContext("/query", exchange -> handle(exchange, demo));',
         '        var events = FastIntentReliableEvents.fromArgs(args);\n'
         '        server.createContext("/query", exchange -> handle(exchange, demo, events));'),
        ('            demo.close();', '            demo.close();\n            events.close();'),
        ('private static void handle(HttpExchange exchange, DemoAssembly demo) throws IOException {',
         'private static void handle(HttpExchange exchange, DemoAssembly demo,\n'
         '            FastIntentReliableEvents events) throws IOException {'),
        ('                send(exchange, 200, "application/json", JSON.writeValueAsString(demo.orchestrator.query(request)));',
         '                long started = System.nanoTime();\n'
         '                String response = JSON.writeValueAsString(demo.orchestrator.query(request));\n'
         '                var result = JSON.readTree(response).path("result");\n'
         '                if ("assistant".equals(result.path("role").asText())\n'
         '                        && !result.hasNonNull("_interrupt") && !result.path("content").asText().isBlank()) {\n'
         '                    events.completed(session, started);\n'
         '                }\n'
         '                send(exchange, 200, "application/json", response);'),
        ('            stream(exchange, demo, request);',
         '            stream(exchange, demo, request, events);'),
        ('private static void stream(HttpExchange exchange, DemoAssembly demo, ServeRequest request) throws IOException {',
         'private static void stream(HttpExchange exchange, DemoAssembly demo, ServeRequest request,\n'
         '            FastIntentReliableEvents events) throws IOException {'),
        ('            demo.orchestrator.streamQuery(request, streamObserver(output));',
         '            demo.orchestrator.streamQuery(request, events.observeStream(\n'
         '                    request.getConversationId(), streamObserver(output)));'),
    )
    for original, replacement in changes:
        if text.count(original) != 1:
            raise ValueError(f"vendor source does not match the fast adapter: {original}")
        text = text.replace(original, replacement)
    app.write_text(text, encoding="utf-8")
    shutil.copyfile(source / "adapter/fast-intent/FastIntentReliableEvents.java",
                    java / "FastIntentReliableEvents.java")
    logging = carrier / "adapter/logging"
    logging.mkdir(parents=True)
    shutil.copyfile(source / "adapter/logging/logback-carrier.xml", logging / "logback-carrier.xml")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", type=Path)
    parser.add_argument("carrier", type=Path)
    args = parser.parse_args()
    stage(args.repository.resolve(), args.carrier.resolve())
