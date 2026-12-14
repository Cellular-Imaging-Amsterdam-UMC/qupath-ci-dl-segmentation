package qupath.ext.cidl;

import javafx.scene.control.Menu;
import javafx.scene.control.MenuItem;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;

public final class CiDeepLearningExtension implements QuPathExtension {
    private Workspace prediction;
    private Workspace training;
    private boolean installed;

    @Override
    public void installExtension(QuPathGUI qupath) {
        if (installed)
            return;
        installed = true;
        var pythonPaths = new java.util.EnumMap<Engine, javafx.beans.property.StringProperty>(Engine.class);
        for (var engine : Engine.values())
            pythonPaths.put(engine, ModelForm.pythonPreference(engine));
        var library = new ModelLibrary(qupath);
        var microSam = new MicroSamTool(qupath, ModelForm.pythonPreference("microsam"));
        var menu = CiUi.menuGroup("CI Deep Learning Segmentation");
        var menuIcon = new javafx.scene.image.ImageView(new javafx.scene.image.Image(
                CiDeepLearningExtension.class.getResourceAsStream("workflow-step.png")));
        menuIcon.setFitWidth(16);
        menuIcon.setFitHeight(16);
        menuIcon.setPreserveRatio(true);
        menu.setGraphic(menuIcon);
        var predict = CiUi.item("Prediction…");
        var train = CiUi.item("Training…");
        predict.setOnAction(event -> {
            if (prediction == null)
                prediction = new Workspace(qupath, false, pythonPaths, library, microSam);
            prediction.show();
        });
        train.setOnAction(event -> {
            if (training == null)
                training = new Workspace(qupath, true, pythonPaths, library, microSam);
            training.show();
        });
        var models = CiUi.item("Model Manager…");
        models.setOnAction(event -> library.show(qupath.getStage(), null, null, selection -> {
            if (selection.preset() != null && selection.preset().training()) {
                if (training == null)
                    training = new Workspace(qupath, true, pythonPaths, library, microSam);
                training.showSelection(selection);
            } else {
                if (prediction == null)
                    prediction = new Workspace(qupath, false, pythonPaths, library, microSam);
                prediction.showSelection(selection);
            }
        }));
        var prompt = CiUi.item("µSAM annotation…", MethodIcons.microSam(16));
        prompt.setOnAction(event -> microSam.show());
        var batch = CiBatch.action(qupath, "CI Deep Learning Segmentation", WorkflowSegmentation::configure, WorkflowSegmentation::run);
        menu.getItems().addAll(predict, batch, train, models, prompt);
        qupath.getMenu("Extensions", true).getItems().add(menu);
        CiGuide.install(qupath, menu);
    }

    @Override
    public String getName() {
        return "CI Deep Learning Segmentation";
    }

    @Override
    public String getDescription() {
        return "Predict, compare and train segmentation models, and annotate interactively with µSAM.";
    }

    @Override
    public Version getQuPathVersion() {
        return Version.parse("0.7.0");
    }
}
