package qupath.ext.cidl;

import javafx.scene.control.*;
import qupath.lib.gui.QuPathGUI;

final class CiGuide {
    static final String BASE = "https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/";
    static final String GUIDE = BASE + "extensions.html#dl-segmentation";

    private static Label badge(String text) {
        var label = new Label(text);
        label.setStyle("-fx-alignment:center;-fx-min-width:18;-fx-min-height:18;-fx-font-size:12px;-fx-font-weight:bold;-fx-background-color:#176d64;-fx-background-radius:5;-fx-text-fill:#d3ffee");
        return label;
    }

    private static MenuItem item(String name, String symbol, Runnable action) {
        var item = new MenuItem(name, badge(symbol));
        item.setOnAction(e -> action.run());
        return item;
    }

    static void install(QuPathGUI gui, Menu menu) {
        var items = menu.getItems();
        menu.getProperties().put("ci.guide", GUIDE);
        items.removeIf(i -> "Open documentation".equals(i.getText()));
        var example = items.stream().filter(i -> "Open example Groovy script".equals(i.getText())).findFirst().orElse(null);
        if (example != null) items.remove(example);
        if (!items.isEmpty() && items.get(items.size()-1) instanceof SeparatorMenuItem) items.remove(items.size()-1);
        var engines = new Menu("Validate Python environment", badge("✓"));
        for (var engine : Engine.values()) {
            if (!engine.usesPython(false)) continue;
            var executable = ModelForm.pythonPreference(engine);
            String imports = switch (engine) {
                case CELLPOSE -> "torch, scipy, importlib.util; import importlib.metadata as md; "
                        + "m='cellpose3_legacy' if importlib.util.find_spec('cellpose3_legacy') else 'cellpose'; "
                        + "assert md.version(m).startswith('3.'), 'Cellpose 3 required'; importlib.import_module(m+'.models'); import numpy";
                case CELLPOSE_SAM -> "torch, cellpose.models, importlib.metadata; assert int(importlib.metadata.version('cellpose').split('.')[0]) >= 4, 'Cellpose 4 required'; import numpy";
                case INSTANSEG -> "torch, instanseg";
                case SPOTIFLOW -> "torch, spotiflow";
                default -> "torch, cistardist_pytorch";
            };
            validate(engines, engine.title, () -> python(executable.get(), imports + ", scipy"));
        }
        var samPython = ModelForm.pythonPreference("microsam");
        validate(engines, "µSAM", () -> python(samPython.get(), "torch, micro_sam"));
        items.add(engines);
        validate(menu, "Validate local models", () -> {
            var report = new StringBuilder();
            for (var engine : Engine.values()) {
                var names = engine.modelPresets(false);
                var missing = new java.util.ArrayList<String>();
                for (String id : names) {
                    try { engine.requireLocalModel(engine.modelChoice(id, false), false); }
                    catch (IllegalArgumentException ex) { missing.add(id); }
                }
                report.append(engine.title).append(" · ").append(names.size()-missing.size()).append("/").append(names.size());
                if (!missing.isEmpty()) report.append(" unavailable: ").append(String.join(", ", missing));
                report.append('\n');
            }
            return report.toString();
        });
        items.add(new SeparatorMenuItem());
        items.add(example != null ? example : item("Open example Groovy script", "G", () -> {
            var editor = gui.getScriptEditor();
            if (editor == null) {
                new Alert(Alert.AlertType.WARNING, "No script editor available.").show();
                return;
            }
            editor.showScript(menu.getText() + " example.groovy", """
                    // https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#dl-segmentation
                    if (getCurrentImageData() == null) { println 'Open a project image first'; return }
                    println getCurrentServer().getMetadata().getChannels()*.name
                    println "Segmented cells: ${getCellObjects().size()}"
                    println getDetectionObjects().take(1).collect { it.measurementList.names }
                    """);
        }));
        items.add(item("Open documentation", "?", () -> QuPathGUI.openInBrowser(GUIDE)));
    }

    private static String python(String executable, String modules) throws Exception {
        if (executable == null || executable.isBlank()) throw new java.io.IOException("No Python executable configured.");
        var file = java.nio.file.Files.createTempFile("ci-python-", ".log");
        try {
            var proc = new ProcessBuilder(executable, "-c", "import sys; import " + modules + "; print(sys.executable,sys.version)")
                    .redirectErrorStream(true).redirectOutput(file.toFile()).start();
            if (!proc.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new java.io.IOException("Python check timed out");
            }
            var output = java.nio.file.Files.readString(file);
            if (proc.exitValue()!=0) throw new java.io.IOException(output);
            return "Imports OK · " + modules.split(";")[0] + "\n" + output;
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    private static void validate(Menu menu, String title, java.util.concurrent.Callable<String> check) {
        var action = item(title, "✓", () -> {});
        action.setOnAction(event -> {
            action.setDisable(true);
            var task = new javafx.concurrent.Task<String>() {
                @Override protected String call() throws Exception { return check.call(); }
            };
            task.setOnSucceeded(e -> {
                action.setDisable(false);
                var dialog = new Alert(Alert.AlertType.INFORMATION, task.getValue());
                dialog.setHeaderText(menu.getText() + " · " + title);
                dialog.show();
            });
            task.setOnFailed(e -> {
                action.setDisable(false);
                var dialog = new Alert(Alert.AlertType.ERROR, task.getException().toString());
                dialog.setHeaderText(menu.getText() + " · " + title);
                dialog.show();
            });
            Thread.ofVirtual().start(task);
        });
        menu.getItems().add(action);
    }


    static Button help() { return help(null); }

    static Button help(String step) {
        var b = new Button("", badge("?"));
        b.setAccessibleText("Open documentation");
        b.setTooltip(new Tooltip("Open documentation"));
        b.setOnAction(e -> QuPathGUI.openInBrowser(step == null ? GUIDE : BASE+"workflow.html#step-"+step));
        return b;
    }
}
