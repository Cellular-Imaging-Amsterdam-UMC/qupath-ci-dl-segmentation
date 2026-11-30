package qupath.ext.cidl;

import com.google.gson.*;
import javafx.collections.FXCollections;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObjects;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class WorkflowSegmentation {
    public static JsonObject configure(QuPathGUI gui, ImageData<BufferedImage> image, JsonObject previous) {
        var gson = new Gson();
        var saved = previous.isEmpty() ? null : gson.fromJson(previous, Prediction.Settings.class);
        var dialog = new Dialog<JsonObject>();
        dialog.initOwner(gui.getStage());
        dialog.setTitle("CI Deep Learning Segmentation · workflow settings");
        var pane = dialog.getDialogPane();
        var css = WorkflowSegmentation.class.getResource("workspace.css");
        if (css != null) pane.getStylesheets().add(css.toExternalForm());
        var button = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(button, ButtonType.CANCEL);
        var engines = new ComboBox<>(FXCollections.observableArrayList(Engine.values()));
        engines.setConverter(new javafx.util.StringConverter<>() {
            @Override public String toString(Engine e) { return e == null ? "" : e.title; }
            @Override public Engine fromString(String s) { return Engine.valueOf(s); }
        });
        var formHost = new javafx.scene.layout.StackPane();
        var forms = new java.util.EnumMap<Engine, ModelForm>(Engine.class);
        var message = new Label("Uses area annotations when available, otherwise the first image plane.");
        message.setWrapText(true);
        engines.valueProperty().addListener((obs, before, engine) -> {
            var form = forms.computeIfAbsent(engine, e -> {
                var created = new ModelForm(e, false, gui.getStage(),
                        new javafx.beans.property.SimpleStringProperty(ModelForm.pythonPreference(e).get()));
                created.updateChannels(Channels.choices(image.getServer()));
                if (saved != null && saved.engine() == e) created.restorePrediction(saved);
                return created;
            });
            formHost.getChildren().setAll(form.content());
        });
        engines.setValue(saved == null ? Engine.CELLPOSE : saved.engine());
        var body = new VBox(9, engines, message, formHost);
        body.setPrefWidth(630);
        pane.setContent(body);
        pane.lookupButton(button).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                pane.setUserData(gson.toJsonTree(forms.get(engines.getValue()).prediction()).getAsJsonObject());
            } catch (RuntimeException e) {
                message.setText(e.getMessage());
                event.consume();
            }
        });
        dialog.setResizable(true);
        dialog.setResultConverter(selected -> selected == button ? (JsonObject)pane.getUserData() : null);
        return dialog.showAndWait().orElse(null);
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> images, JsonObject settings, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        if (settings.isEmpty()) throw new IllegalArgumentException("Configure the segmentation step before running.");
        var s = new Gson().fromJson(settings, Prediction.Settings.class);
        for (int i = 0; i < images.size(); i++) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            var entry = images.get(i);
            final int index = i;
            var job = new Job(message -> progress.accept((double)index / images.size(), entry.getImageName() + " · " + message));
            var monitor = Thread.ofVirtual().start(() -> {
                try {
                    while (!cancelled.getAsBoolean()) Thread.sleep(100);
                    job.cancel();
                } catch (InterruptedException ignored) {}
            });
            var data = entry.readImageData();
            try (var server = data.getServer()) {
                var hierarchy = data.getHierarchy();
                var areas = hierarchy.getAnnotationObjects().stream().filter(o -> o.hasROI() && o.getROI().isArea())
                        .map(o -> new Prediction.Region(o, o.getROI())).toList();
                if (areas.isEmpty()) {
                    var roi = ROIs.createRectangleROI(0, 0, server.getWidth(), server.getHeight(), ImagePlane.getDefaultPlane());
                    var parent = PathObjects.createAnnotationObject(roi);
                    parent.setName("Workflow segmentation region");
                    hierarchy.addObject(parent);
                    areas = List.of(new Prediction.Region(parent, roi));
                }
                Prediction.run(job, data, areas, s);
                if (cancelled.getAsBoolean()) throw new CancellationException();
                var path = new java.util.concurrent.FutureTask<>(() -> {
                    if (gui.getProject() != project || cancelled.getAsBoolean()) throw new CancellationException();
                    entry.saveImageData(data);
                    return null;
                });
                javafx.application.Platform.runLater(path);
                path.get();
            } finally {
                monitor.interrupt();
            }
            progress.accept((double)(i + 1) / images.size(), entry.getImageName() + " · Saved");
        }
        return images;
    }

    private WorkflowSegmentation() {}
}
