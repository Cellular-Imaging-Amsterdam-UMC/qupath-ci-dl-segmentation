package qupath.ext.cidl;

import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.StringProperty;
import javafx.beans.value.ChangeListener;
import javafx.collections.ListChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.VPos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.shape.Polyline;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.WindowEvent;
import org.controlsfx.glyphfont.FontAwesome;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.dialogs.ProjectDialogs;
import qupath.lib.gui.tools.IconFactory;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ServerTools;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.objects.hierarchy.events.PathObjectHierarchyEvent.HierarchyEventType;
import qupath.lib.objects.hierarchy.events.PathObjectHierarchyListener;
import qupath.lib.projects.ProjectImageEntry;


import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

final class Workspace {
    private static final double PREDICTION_MIN_WIDTH = 750;
    private static final double TRAINING_MIN_HEIGHT = 630;
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(Workspace.class);
    private final QuPathGUI qupath;
    private final ImageData<BufferedImage> workflowImage;
    private Prediction.Settings workflowResult;
    private final javafx.scene.control.CheckBox replacePrior = new javafx.scene.control.CheckBox(
            "Replace detections previously created by this step");
    private final boolean training;
    private final Stage stage = new Stage();
    private final TabPane tabs = new TabPane();
    private final Map<Engine, ModelForm> forms = new EnumMap<>(Engine.class);
    private final TextArea log = new TextArea();
    private final Label status = new Label("Ready");
    private final Label context = new Label();
    private final Button chooseImages = CiUi.button("Choose images…");
    private final Button addCurrentImage = CiUi.button("Add current open image");
    private final Tooltip addCurrentTooltip = new Tooltip();
    private final Button addClasses = CiUi.button("Add region classes");
    private final Button addTraining = CiUi.button("Add Training Rectangle");
    private final Button addValidation = CiUi.button("Add Validation Rectangle");
    private final Button toggleRectangleLocks = new Button();
    private final Button run;
    private final Button cancel = CiUi.button("Stop");
    private final LossChart loss;
    private final List<ProjectImageEntry<BufferedImage>> selected = new ArrayList<>();
    private final TrainingSelectionSummary trainingSummary;
    private final HashSet<QuPathViewer> observedTrainingViewers = new HashSet<>();
    private final ChangeListener<ImageData<BufferedImage>> trainingViewerListener =
            (observable, before, after) -> Platform.runLater(() -> {
                if (stage.isShowing())
                    updateContext();
            });
    private final ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean logScheduled = new AtomicBoolean();
    private final AtomicBoolean rectangleRefreshScheduled = new AtomicBoolean();
    private PathObjectHierarchy rectangleHierarchy;
    private final PathObjectHierarchyListener rectangleListener = event -> {
        if (event.isChanging() || event.isObjectMeasurementEvent())
            return;
        if (event.getEventType() == HierarchyEventType.ADDED || event.isObjectClassificationEvent()) {
            var changed = event.getChangedObjects();
            if (changed.stream().anyMatch(TrainingSelectionSummary::isRectangle)) {
                Platform.runLater(() -> {
                    if (rectangleHierarchy == event.getHierarchy()
                            && changed.stream().anyMatch(object -> object.getParent() != null
                                    && TrainingSelectionSummary.isRectangle(object)))
                        addCurrentImage();
                });
            }
        }
        if (Platform.isFxApplicationThread()) {
            refreshRectangleLockIndicator();
        } else if (rectangleRefreshScheduled.compareAndSet(false, true)) {
            Platform.runLater(() -> {
                rectangleRefreshScheduled.set(false);
                refreshRectangleLockIndicator();
            });
        }
    };
    private FontAwesome.Glyph rectangleLockGlyph;
    private Job active;
    private ModelComparison comparison;
    private Node comparisonPane;
    private double expandedHeight;
    private boolean expandedMaximized;
    private double compactChrome;
    private final ModelLibrary modelLibrary;

    Workspace(QuPathGUI qupath, boolean training, Map<Engine, StringProperty> pythonPaths,
              ModelLibrary library, MicroSamTool microSam) {
        this(qupath, training, pythonPaths, library, microSam, qupath.getStage(), null);
    }

    private Workspace(QuPathGUI qupath, boolean training, Map<Engine, StringProperty> pythonPaths,
              ModelLibrary library, MicroSamTool microSam, javafx.stage.Window owner, ImageData<BufferedImage> workflowImage) {
        this.qupath = qupath;
        this.modelLibrary = library;
        this.workflowImage = workflowImage;
        this.training = training;
        this.loss = training ? new LossChart() : null;
        this.trainingSummary = training ? new TrainingSelectionSummary() : null;
        var heading = training ? "Training" : "Prediction";
        stage.initOwner(owner);
        stage.setTitle("CI Deep Learning Segmentation · " + heading + (workflowImage == null ? "" : " · Workflow settings"));
        if (workflowImage != null && owner == qupath.getStage()) stage.initModality(javafx.stage.Modality.WINDOW_MODAL);
        stage.setMinWidth(training ? 570 : PREDICTION_MIN_WIDTH);
        stage.setMinHeight(training ? TRAINING_MIN_HEIGHT : 510);
        WindowIcon.apply(stage);
        if (workflowImage == null) qupath.getStage().addEventHandler(WindowEvent.WINDOW_HIDING, event -> {
            if (active != null)
                active.cancel();
        });

        var title = new Label("Deep Learning " + heading);
        title.getStyleClass().add("workspace-title");
        context.getStyleClass().add("note");
        context.setWrapText(true);
        var headingText = new VBox(4, title, context);
        var header = new HBox(10, WindowIcon.view(32), headingText, CiGuide.help());
        var localModels = CiUi.menu("Choose local model…");
        localModels.setId("ci-dl-load-local-model");
        HBox.setHgrow(headingText, Priority.ALWAYS);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("workspace-header");

        var engines = Engine.values();
        for (var engine : engines) {
            var form = new ModelForm(engine, training, stage, pythonPaths.get(engine), library);
            var tab = new Tab(engine.title, form.content());
            tab.setGraphic(MethodIcons.view(engine, 15));
            tab.setUserData(engine);
            tabs.getTabs().add(tab);
            forms.put(engine, form);
            var item = CiUi.item(engine.title);
            item.setOnAction(event -> {
                form.browseLocalModel();
                refreshModels();
                if (!tab.isDisable()) tabs.getSelectionModel().select(tab);
            });
            localModels.getItems().add(item);
        }
        header.getChildren().add(localModels);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.setMinHeight(160);
        VBox.setVgrow(tabs, Priority.ALWAYS);

        var content = new VBox(8);
        var top = new VBox(header);
        var trainingHint = new Label();
        if (training) {
            chooseImages.setGraphic(IconFactory.createNode(FontAwesome.Glyph.PICTURE_ALT, 14));
            addCurrentImage.setGraphic(IconFactory.createNode(FontAwesome.Glyph.PLUS_CIRCLE, 14));
            addClasses.setGraphic(IconFactory.createNode(FontAwesome.Glyph.TAGS, 14));
            addTraining.setGraphic(IconFactory.createNode(FontAwesome.Glyph.SQUARE_ALT, 14));
            addValidation.setGraphic(IconFactory.createNode(FontAwesome.Glyph.CHECK_SQUARE_ALT, 14));
            chooseImages.setOnAction(event -> chooseImages());
            addCurrentImage.setId("add-current-training-image");
            addCurrentImage.setTooltip(addCurrentTooltip);
            addCurrentImage.setOnAction(event -> addCurrentImage());
            addClasses.setOnAction(event -> addClasses());
            addTraining.setOnAction(event -> addRectangle("Training"));
            addValidation.setOnAction(event -> addRectangle("Validation"));
            toggleRectangleLocks.setId("toggle-rectangle-locks");
            toggleRectangleLocks.setMinWidth(32);
            toggleRectangleLocks.setPrefWidth(32);
            toggleRectangleLocks.setMaxWidth(32);
            toggleRectangleLocks.setTooltip(new Tooltip());
            toggleRectangleLocks.setOnAction(event -> toggleRectangleLocks());
            addCurrentImage.getStyleClass().add("training-image-action");
            var imageActions = trainingActions("Images", addCurrentImage, chooseImages);
            var annotationActions = trainingActions("Annotate", addTraining, addValidation,
                    toggleRectangleLocks, addClasses, microSam.toggle());
            addClasses.setTooltip(new Tooltip("Make the Training and Validation classes available for manual annotation."));
            var selectedTab = tabs.getSelectionModel().selectedItemProperty();
            trainingHint.textProperty().bind(Bindings.createStringBinding(() -> {
                String regions = "Lock rectangles before labeling. ";
                if (selectedTab.get() == null)
                    return regions;
                return switch ((Engine) selectedTab.get().getUserData()) {
                    case SPOTIFLOW -> regions + "Mark spots with points or area centroids.";
                    case STARDIST_QP -> regions + "Train from instance annotations and save an ONNX model for QuPath.";
                    default -> regions + "Draw one area annotation per instance.";
                };
            }, selectedTab));
            trainingHint.setWrapText(true);
            trainingHint.getStyleClass().add("note");
            var toolbar = new VBox(6, trainingSummary.content(), imageActions, annotationActions, trainingHint);
            toolbar.getStyleClass().add("card");
            VBox.setMargin(toolbar, new Insets(8, 10, 0, 10));
            top.getChildren().add(toolbar);
        }
        content.getChildren().add(tabs);
        if (!training && workflowImage == null) {
            comparison = new ModelComparison(qupath, () -> activeForm().prediction(),
                    () -> activeForm().selectedModelName(), this::enqueue);
            comparisonPane = comparison.pane();
            content.getChildren().add(comparisonPane);
            stage.addEventHandler(WindowEvent.WINDOW_HIDING, event -> comparison.hidden());
        }
        log.setEditable(false);
        log.setWrapText(false);
        double logHeight = training ? 79 : 106;
        log.setMinHeight(logHeight);
        log.setPrefHeight(logHeight);
        log.setMaxHeight(logHeight);
        log.getStyleClass().add("runtime-log");
        if (workflowImage == null) content.getChildren().add(card("Run log", log));
        else {
            replacePrior.setTooltip(new javafx.scene.control.Tooltip(
                    "Only detections and cells tagged with the same workflow name and step ID are replaced. Manual objects and annotations are kept."));
            content.getChildren().add(replacePrior);
        }
        if (loss != null)
            content.getChildren().add(loss.content());
        content.getStyleClass().add("workspace-body");

        run = CiUi.button(workflowImage != null ? "Save step" : training ? "Start training" : "Run prediction");
        run.getStyleClass().add("primary");
        run.setOnAction(event -> start());
        if (comparison != null)
            comparison.busyProperty().addListener((obs, before, busy) -> refreshRunAvailability());
        tabs.getSelectionModel().selectedItemProperty().addListener((obs, before, after) -> refreshRunAvailability());
        forms.values().forEach(form -> form.modelProperty().addListener((obs, before, after) -> refreshModels()));
        cancel.setDisable(true);
        cancel.setOnAction(event -> {
            if (active != null) {
                active.cancel();
                status.setText("Stopping…");
                cancel.setDisable(true);
            }
        });
        if (workflowImage != null) {
            cancel.setText("Cancel");
            cancel.setGraphic(null);
            CiUi.decorate(cancel);
            cancel.setDisable(false);
            cancel.setOnAction(event -> stage.hide());
        }
        status.setMinWidth(0);
        status.setMaxWidth(Double.MAX_VALUE);
        var footer = new HBox(8, status, cancel, run);
        HBox.setHgrow(status, Priority.ALWAYS);
        footer.setAlignment(Pos.CENTER_LEFT);
        footer.getStyleClass().add("workspace-footer");
        var root = new BorderPane(content, top, null, footer, null);
        root.getStyleClass().add("ci-dl");
        if (training)
            addCollapseButton(header, root, content, footer, trainingHint);
        var scene = new Scene(root, training ? 800 : 790, training ? 900 : 775);
        scene.getStylesheets().add(Workspace.class.getResource("workspace.css").toExternalForm());
        stage.setScene(scene);

        if (workflowImage == null) qupath.imageDataProperty().addListener((value, before, after) -> updateContext());
        if (training) {
            stage.showingProperty().addListener((value, before, after) -> {
                observeTrainingViewers();
                if (after)
                    updateContext();
                else {
                    trainingSummary.clear();
                    observeRectangleHierarchy();
                }
            });
            qupath.getAllViewers().addListener((ListChangeListener<QuPathViewer>) change -> {
                if (stage.isShowing()) {
                    observeTrainingViewers();
                    Platform.runLater(this::updateContext);
                }
            });
            qupath.projectProperty().addListener((value, before, after) -> {
                selected.clear();
                updateContext();
            });
        }
        updateContext();
    }

    static Prediction.Settings workflow(QuPathGUI gui, javafx.stage.Window owner, ImageData<BufferedImage> image,
                                        Prediction.Settings saved, javafx.beans.property.BooleanProperty replace) {
        var paths = new EnumMap<Engine, StringProperty>(Engine.class);
        for (var engine : Engine.values())
            paths.put(engine, new javafx.beans.property.SimpleStringProperty(ModelForm.pythonPreference(engine).get()));
        var workspace = new Workspace(gui, false, paths, new ModelLibrary(gui), null, owner, image);
        if (saved != null) {
            var engine = saved.engine();
            workspace.forms.get(engine).restorePrediction(saved);
            workspace.refreshModels();
            workspace.tabs.getTabs().stream().filter(tab -> tab.getUserData() == engine)
                    .findFirst().ifPresent(workspace.tabs.getSelectionModel()::select);
            workspace.refreshRunAvailability();
        }
        workspace.replacePrior.setSelected(replace.get());
        workspace.stage.showAndWait();
        replace.set(workspace.replacePrior.isSelected());
        return workspace.workflowResult;
    }

    void showSelection(ModelLibrary.Selection selection) {
        var engine = selection.model().entry().engine();
        show();
        tabs.getTabs().stream().filter(tab -> tab.getUserData() == engine).findFirst().ifPresent(tab -> {
            tabs.getSelectionModel().select(tab);
            forms.get(engine).applySelection(selection);
        });
    }

    void show() {
        updateContext();
        refreshModels();
        stage.show();
        stage.toFront();
    }

    private static HBox trainingActions(String title, ButtonBase... buttons) {
        var label = new Label(title);
        label.getStyleClass().add("training-action-heading");
        label.setMinWidth(64);
        var actions = new FlowPane(7, 5, buttons);
        actions.setPrefWrapLength(660);
        actions.setRowValignment(VPos.CENTER);
        HBox.setHgrow(actions, Priority.ALWAYS);
        var row = new HBox(8, label, actions);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private void addCollapseButton(HBox header, BorderPane root, VBox content, HBox footer,
                                   Node trainingHint) {
        var toggle = new ToggleButton();
        toggle.setId("training-layout-toggle");
        toggle.setMinWidth(34);
        toggle.setPrefWidth(34);
        toggle.setMaxWidth(34);
        var glyph = new Polyline(0, 5, 5, 0, 10, 5);
        glyph.getStyleClass().add("window-toggle-glyph");
        toggle.setGraphic(glyph);
        var tooltip = new Tooltip("Collapse training window");
        toggle.setAccessibleText(tooltip.getText());
        toggle.setTooltip(tooltip);
        header.getChildren().add(toggle);
        toggle.setOnAction(event -> {
            boolean collapsed = toggle.isSelected();
            tooltip.setText(collapsed ? "Expand training window" : "Collapse training window");
            toggle.setAccessibleText(tooltip.getText());
            glyph.setRotate(collapsed ? 180 : 0);
            context.setWrapText(!collapsed);
            trainingHint.setVisible(!collapsed);
            trainingHint.setManaged(!collapsed);
            if (collapsed) {
                expandedHeight = stage.getHeight();
                expandedMaximized = stage.isMaximized();
                compactChrome = Math.max(0, stage.getHeight() - stage.getScene().getHeight());
                if (expandedMaximized) {
                    var x = stage.getX();
                    var y = stage.getY();
                    var width = stage.getWidth();
                    stage.setMaximized(false);
                    stage.setX(x);
                    stage.setY(y);
                    stage.setWidth(width);
                }
                root.setCenter(null);
                root.applyCss();
                sizeCompactWindow(root, footer);
            } else {
                stage.setMaxHeight(Double.MAX_VALUE);
                stage.setMinHeight(TRAINING_MIN_HEIGHT);
                root.setCenter(content);
                stage.setHeight(expandedHeight);
                if (expandedMaximized)
                    stage.setMaximized(true);
            }
        });
        root.widthProperty().addListener((observable, before, after) -> {
            if (toggle.isSelected())
                Platform.runLater(() -> {
                    if (toggle.isSelected())
                        sizeCompactWindow(root, footer);
                });
        });
    }

    private void sizeCompactWindow(BorderPane root, HBox footer) {
        var width = stage.getScene().getWidth();
        var height = Math.ceil(compactChrome + root.getTop().prefHeight(width) + footer.prefHeight(width) + 1);
        stage.setMaxHeight(Double.MAX_VALUE);
        stage.setMinHeight(height);
        stage.setMaxHeight(height);
        stage.setHeight(height);
    }

    static VBox card(String title, Node... nodes) {
        var heading = new Label(title);
        heading.getStyleClass().add("card-heading");
        var box = new VBox(5, heading);
        box.getChildren().addAll(nodes);
        box.getStyleClass().add("card");
        return box;
    }

    private void observeTrainingViewers() {
        var viewers = stage.isShowing() ? List.copyOf(qupath.getAllViewers()) : List.<QuPathViewer>of();
        observedTrainingViewers.removeIf(viewer -> {
            if (viewers.contains(viewer))
                return false;
            viewer.imageDataProperty().removeListener(trainingViewerListener);
            return true;
        });
        for (var viewer : viewers) {
            if (observedTrainingViewers.add(viewer))
                viewer.imageDataProperty().addListener(trainingViewerListener);
        }
    }

    private void updateContext() {
        if (workflowImage != null) {
            context.setText("Workflow settings · Area annotations or the full image at each Z and T");
            var channels = Channels.choices(workflowImage.getServer());
            forms.values().forEach(form -> {
                form.updateChannels(channels);
                form.updateCalibration(workflowImage.getServer().getPixelCalibration());
            });
            refreshModels();
            return;
        }
        var data = qupath.getImageData();
        List<Channels.Choice> channels = List.of();
        if (training) {
            var project = qupath.getProject();
            if (project == null)
                selected.clear();
            else if (!selected.isEmpty()) {
                var projectImages = new HashSet<>(project.getImageList());
                selected.removeIf(entry -> !projectImages.contains(entry));
            }
            var entry = project == null || data == null ? null : project.getEntry(data);
            chooseImages.setDisable(active != null || project == null);
            boolean alreadySelected = selected.contains(entry);
            addCurrentImage.setDisable(active != null || entry == null || alreadySelected);
            addCurrentTooltip.setText(project == null ? "Open a QuPath project first."
                    : data == null ? "Open an image from the project."
                    : entry == null ? "This image is outside the active project."
                    : alreadySelected ? "This image is already selected for training."
                    : "Include the open project image in the training selection.");
            addClasses.setDisable(active != null || project == null);
            addTraining.setDisable(active != null || data == null);
            addValidation.setDisable(active != null || data == null);
            refreshRunAvailability();
            observeRectangleHierarchy();

            Map<ProjectImageEntry<BufferedImage>, ImageData<BufferedImage>> open =
                    project == null || selected.isEmpty() ? Map.of() : openImages();
            if (stage.isShowing())
                trainingSummary.update(selected, open);
            if (project == null) {
                context.setText("Open a QuPath project to add training images.");
            } else if (selected.isEmpty()) {
                context.setText("Add a project image or create a Training or Validation rectangle to get started.");
            } else {
                var reference = alreadySelected ? entry : selected.getFirst();
                var live = open.get(reference);
                var metadata = live != null ? live.getServer().getMetadata()
                        : reference.getServerBuilder().getMetadata().orElse(null);
                if (metadata != null)
                    channels = Channels.choices(metadata);
                context.setText("Channels from " + reference.getImageName()
                        + (channels.isEmpty() ? " · Open this image to load its channels." : ""));
            }
        } else if (data == null) {
            context.setText("Open an image and select one or more area annotations.");
        } else {
            context.setText(ServerTools.getDisplayableImageName(data.getServer()) + " · Predictions use selected area annotations.");
            channels = Channels.choices(data.getServer());
        }
        for (var form : forms.values()) {
            form.updateChannels(channels);
            form.updateCalibration(data == null ? null : data.getServer().getPixelCalibration());
            if (training)
                form.setTrainingImagesSelected(!selected.isEmpty());
        }
    }

    private void addCurrentImage() {
        var entry = includeTrainingImage(qupath.getImageData());
        if (entry != null)
            status.setText("Added " + entry.getImageName() + " to training images.");
    }

    private ProjectImageEntry<BufferedImage> includeTrainingImage(ImageData<BufferedImage> data) {
        var project = qupath.getProject();
        if (active != null || project == null || data == null)
            return null;
        var entry = project.getEntry(data);
        if (entry == null || selected.contains(entry))
            return null;
        selected.add(entry);
        updateContext();
        return entry;
    }

    private void chooseImages() {
        var project = qupath.getProject();
        if (project == null)
            return;
        CiUi.chooseImages(qupath, stage, project.getImageList(), selected, "Training images",
                "Select the images that contain Training or Validation rectangles.").ifPresent(chosen -> {
            if (qupath.getProject() != project) return;
            selected.clear();
            selected.addAll(chosen);
            updateContext();
        });
    }

    private void addClasses() {
        registerClasses(List.of(PathClass.fromString("Training"), PathClass.fromString("Validation")));
        status.setText("Training and Validation classes are available.");
    }

    private void registerClasses(List<PathClass> additions) {
        var classes = qupath.getAvailablePathClasses();
        for (var pathClass : additions) {
            if (!classes.contains(pathClass))
                classes.add(pathClass);
        }
        var project = qupath.getProject();
        if (project != null)
            project.setPathClasses(classes);
    }

    private void addRectangle(String classification) {
        var viewer = qupath.getViewer();
        var data = qupath.getImageData();
        if (active != null || viewer == null || data == null)
            return;
        int side = activeForm().rectangleSide();
        var server = data.getServer();
        var hierarchy = data.getHierarchy();
        try {
            var roi = Training.placeRectangle(server.getWidth(), server.getHeight(), viewer.getCenterPixelX(),
                    viewer.getCenterPixelY(), side, viewer.getImagePlane(),
                    Training.snapshot(hierarchy.getAnnotationObjects()));
            var pathClass = PathClass.fromString(classification);
            var annotation = PathObjects.createAnnotationObject(roi, pathClass);
            if (hierarchy.insertPathObject(annotation, true)) {
                registerClasses(List.of(pathClass));
                viewer.setSelectedObject(annotation);
                viewer.setCenterPixelLocation(roi.getCentroidX(), roi.getCentroidY());
                var addedImage = includeTrainingImage(data);
                status.setText("Added a " + classification + " rectangle (" + side + " × " + side + " px)."
                        + (addedImage == null ? "" : " Image added to training selection."));
            }
        } catch (IllegalArgumentException e) {
            status.setText(e.getMessage());
            enqueue("Error · " + e.getMessage());
        }
    }

    private void observeRectangleHierarchy() {
        var data = qupath.getImageData();
        var next = stage.isShowing() && data != null ? data.getHierarchy() : null;
        if (rectangleHierarchy != next) {
            if (rectangleHierarchy != null)
                rectangleHierarchy.removeListener(rectangleListener);
            rectangleHierarchy = next;
            if (rectangleHierarchy != null)
                rectangleHierarchy.addListener(rectangleListener);
        }
        refreshRectangleLockIndicator();
    }

    private void refreshRectangleLockIndicator() {
        var rectangles = rectangleHierarchy == null ? List.<PathObject>of() : TrainingSelectionSummary.rectangles(rectangleHierarchy);
        boolean hasRectangles = !rectangles.isEmpty();
        boolean allLocked = hasRectangles && rectangles.stream().allMatch(PathObject::isLocked);
        var glyph = allLocked ? FontAwesome.Glyph.LOCK : FontAwesome.Glyph.UNLOCK;
        if (rectangleLockGlyph != glyph) {
            rectangleLockGlyph = glyph;
            var icon = IconFactory.createNode(glyph, 16);
            if (allLocked)
                icon.getStyleClass().add("rectangle-lock-active");
            toggleRectangleLocks.setGraphic(icon);
        }
        String message;
        if (!hasRectangles)
            message = "This image has no Training or Validation rectangles.";
        else if (allLocked)
            message = "All Training and Validation rectangles are locked. Click to unlock them.";
        else
            message = "At least one Training or Validation rectangle is unlocked. Click to lock them all.";
        toggleRectangleLocks.setAccessibleText(message);
        toggleRectangleLocks.getTooltip().setText(message);
        toggleRectangleLocks.setDisable(active != null || !hasRectangles);
    }

    private void toggleRectangleLocks() {
        var hierarchy = rectangleHierarchy;
        if (active != null || hierarchy == null)
            return;
        var rectangles = TrainingSelectionSummary.rectangles(hierarchy);
        if (rectangles.isEmpty())
            return;
        boolean lock = !rectangles.stream().allMatch(PathObject::isLocked);
        rectangles.forEach(object -> object.setLocked(lock));
        hierarchy.fireObjectsChangedEvent(this, rectangles);
        var count = rectangles.size();
        status.setText((lock ? "Locked " : "Unlocked ") + count
                + (count == 1 ? " rectangle in this image." : " rectangles in this image."));
    }

    private ModelForm activeForm() {
        var tab = tabs.getSelectionModel().getSelectedItem();
        return tab == null ? null : forms.get((Engine) tab.getUserData());
    }

    private void refreshModels() {
        var registered = modelLibrary == null ? List.<ModelLibrary.Choice>of() : modelLibrary.snapshot(false).models();
        for (var tab : tabs.getTabs()) {
            var engine = (Engine) tab.getUserData();
            boolean available = forms.get(engine).modelProblem() == null
                    || engine.modelPresets(training).stream().anyMatch(name -> engine.available(name, training))
                    || registered.stream().anyMatch(choice -> choice.entry().engine() == engine &&
                            modelLibrary.available(choice, training));
            tab.setDisable(!available);
            tab.setTooltip(available ? null : new Tooltip("Missing " + engine.title + " model files."));
        }
        var selectedTab = tabs.getSelectionModel().getSelectedItem();
        if (selectedTab == null || selectedTab.isDisable())
            tabs.getTabs().stream().filter(tab -> !tab.isDisable()).findFirst().ifPresent(tabs.getSelectionModel()::select);
        refreshRunAvailability();
    }

    private void refreshRunAvailability() {
        var form = activeForm();
        var problem = form == null ? "Choose a locally installed model." : form.modelProblem();
        run.setDisable(active != null || (comparison != null && comparison.busyProperty().get())
                || (training && selected.isEmpty()) || problem != null);
        run.setTooltip(problem == null ? null : new Tooltip(problem));
        if (comparisonPane != null) comparisonPane.setDisable(active != null || problem != null);
    }

    private Map<ProjectImageEntry<BufferedImage>, ImageData<BufferedImage>> openImages() {
        var result = new HashMap<ProjectImageEntry<BufferedImage>, ImageData<BufferedImage>>();
        var project = qupath.getProject();
        for (var viewer : qupath.getAllViewers()) {
            var data = viewer.getImageData();
            if (data != null) {
                var entry = project.getEntry(data);
                if (entry != null)
                    result.put(entry, data);
            }
        }
        var current = qupath.getImageData();
        if (current != null) {
            var entry = project.getEntry(current);
            if (entry != null)
                result.put(entry, current);
        }
        return result;
    }

    private void start() {
        if (active != null)
            return;
        refreshRunAvailability();
        if (run.isDisabled()) return;
        var form = activeForm();
        var engine = form.engine;
        try {
            if (workflowImage != null) {
                workflowResult = form.prediction();
                stage.hide();
                return;
            }
            if (training) {
                var project = qupath.getProject();
                if (project == null || selected.isEmpty())
                    throw new IllegalArgumentException("Open a project and choose the images to train on.");
                var open = openImages();
                var sources = new ArrayList<Training.Source>();
                for (var entry : selected) {
                    var data = open.get(entry);
                    var marks = data == null ? List.<Training.Mark>of()
                            : Training.snapshot(data.getHierarchy().getAnnotationObjects());
                    sources.add(new Training.Source(entry, data, marks));
                }
                var settings = form.training(project.getPath().toAbsolutePath().getParent());
                var projectPath = project.getPath();
                launch(engine, job -> {
                    Training.run(job, sources, settings);
                    try {
                        ModelLibrary.trained(projectPath, settings);
                        job.log("Model registered in project presets.");
                    } catch (java.io.IOException e) {
                        job.log("Model was saved. Could not update the Model Manager · " + message(e));
                    }
                });
            } else {
                var data = qupath.getImageData();
                if (data == null)
                    throw new IllegalArgumentException("Open an image first.");
                var regions = Prediction.selectedRegions(data);
                if (regions.isEmpty())
                    throw new IllegalArgumentException("Select at least one area annotation or TMA core in the viewer.");
                var settings = form.prediction();
                launch(engine, job -> Prediction.run(job, data, regions, settings));
            }
        } catch (RuntimeException e) {
            if (workflowImage == null) enqueue("Error · " + message(e));
            status.setText(workflowImage == null ? "Check inputs" : message(e));
        }
    }

    @FunctionalInterface
    private interface Work {
        void run(Job job) throws Exception;
    }

    private void launch(Engine engine, Work work) {
        log.clear();
        if (loss != null)
            loss.clear();
        var job = new Job(this::enqueue);
        active = job;
        run.setDisable(true);
        if (comparisonPane != null)
            comparisonPane.setDisable(true);
        tabs.setDisable(true);
        chooseImages.setDisable(true);
        addCurrentImage.setDisable(true);
        addClasses.setDisable(true);
        addTraining.setDisable(true);
        addValidation.setDisable(true);
        toggleRectangleLocks.setDisable(true);
        cancel.setDisable(false);
        status.setText(training ? "Training…" : "Predicting…");
        enqueue(engine.title + (training ? " training started." : " prediction started."));
        Thread.ofVirtual().name("CI DL " + engine.id).start(() -> {
            var outcome = "Finished";
            try {
                work.run(job);
            } catch (CancellationException e) {
                outcome = "Stopped";
                enqueue("Stopped.");
            } catch (Exception | LinkageError e) {
                outcome = job.isCancelled() ? "Stopped" : "Failed";
                enqueue(outcome + " · " + message(e));
                if (!job.isCancelled())
                    LOGGER.warn("CI Deep Learning Segmentation job failed", e);
            }
            var finalOutcome = outcome;
            Platform.runLater(() -> {
                flushLog();
                if (loss != null)
                    loss.finish();
                active = null;
                refreshRunAvailability();
                tabs.setDisable(false);
                cancel.setDisable(true);
                status.setText(finalOutcome);
                updateContext();
            });
        });
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private void enqueue(String line) {
        pending.add(line);
        scheduleLog();
    }

    private void scheduleLog() {
        if (logScheduled.compareAndSet(false, true))
            Platform.runLater(this::flushLog);
    }

    private void flushLog() {
        var text = new StringBuilder();
        for (String line; (line = pending.poll()) != null; ) {
            if (loss == null || !loss.accept(line))
                text.append(line).append('\n');
        }
        if (!text.isEmpty()) {
            log.appendText(text.toString());
            if (log.getLength() > 75_000)
                log.deleteText(0, log.getLength() - 65_000);
            log.positionCaret(log.getLength());
        }
        logScheduled.set(false);
        if (!pending.isEmpty())
            scheduleLog();
    }
}
