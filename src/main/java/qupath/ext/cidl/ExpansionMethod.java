package qupath.ext.cidl;

enum ExpansionMethod {
    AUTO("Automatic"), QUPATH("QuPath"), PYTHON("Python");

    static final int MAX_NATIVE_AXIS = 2048;
    static final String LABEL = "Cell expansion method";
    static final String HELP = "Automatic uses Python (NumPy and SciPy) when the original width or height exceeds "
            + MAX_NATIVE_AXIS + " px. Otherwise it uses QuPath.";
    private final String label;

    ExpansionMethod(String label) { this.label = label; }

    boolean usePython(int width, int height) {
        return this == PYTHON || this == AUTO && (width > MAX_NATIVE_AXIS || height > MAX_NATIVE_AXIS);
    }

    @Override public String toString() { return label; }
}
