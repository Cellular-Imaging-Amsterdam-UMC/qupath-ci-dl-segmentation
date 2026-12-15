package qupath.ext.cidl;

import com.google.gson.Gson;
import javafx.application.Platform;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

final class Job implements AutoCloseable {
    private final Consumer<String> output;
    private final boolean headless;
    private volatile boolean cancelled;
    private Process process;
    private Path session;
    private String interpreter;
    private java.io.BufferedWriter requests;
    private BufferedReader replies;
    private boolean batch;
    int predictionLimit=PredictionTiles.MAX_SIDE;

    void enableBatch() { batch=true; }
    boolean isBatch() { return batch; }

    private void exchange(String executable, Path work, Map<String,Object> config) throws IOException {
        if (session == null) {
            session = Files.createTempDirectory("ci-seg-step-");
            interpreter = executable;
            var builder = pythonProcess(executable,session,"--workflow");
            synchronized(this) {
                check();
                process=builder.start();
            }
            requests=process.outputWriter(StandardCharsets.UTF_8);
            replies=process.inputReader(StandardCharsets.UTF_8);
        }
        if (!interpreter.equals(executable)) throw new IOException("Inconsistent Python environment in one workflow step.");
        var done="CI_DONE_"+java.util.UUID.randomUUID();
        requests.write(new Gson().toJson(Map.of("work",work.toAbsolutePath().toString(),"config",config,"done",done)));
        requests.newLine();
        requests.flush();
        String last="",memoryFailure="";
        for(String line; (line=replies.readLine())!=null;) {
            check();
            if(done.equals(line)) return;
            if(!line.isBlank()) {log(line);last=line;if(PredictionTiles.retryable(line))memoryFailure=line;}
        }
        check();
        throw new IOException("Python stopped during "+config.get("task")+". "+(memoryFailure.isEmpty()?last:memoryFailure));
    }

    @Override public void close() {
        batch=false;
        if(session==null) return;
        try {
            if(requests!=null) requests.close();
            if(process!=null) process.waitFor(5,java.util.concurrent.TimeUnit.SECONDS);
        } catch(InterruptedException e) {Thread.currentThread().interrupt();}
        catch(IOException ignored) { /* Already closed after a failure or Stop. */ }
        finally {
            if(process!=null && process.isAlive())terminate(process);
            if(replies!=null)try{replies.close();}catch(IOException ignored){}
            cleanup(session,this::log);
            session=null;requests=null;replies=null;process=null;interpreter=null;
        }
    }


    Job(Consumer<String> output) { this(output, false); }

    Job(Consumer<String> output, boolean headless) {
        this.output = output;
        this.headless = headless;
    }

    void log(String line) {
        output.accept(line);
    }

    void check() {
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new CancellationException();
    }

    boolean isCancelled() {
        return cancelled;
    }

    synchronized void cancel() {
        cancelled = true;
        if (process != null)
            terminate(process);
    }

    private static void terminate(Process process) {
        var descendants = process.descendants().toList();
        descendants.reversed().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    void python(String executable, Path work, Map<String, Object> config) throws IOException, InterruptedException {
        check();
        if(batch) {
            exchange(executable,work,config);
            return;
        }
        var manifest = work.resolve("job.json");
        Files.writeString(manifest, new Gson().toJson(config));
        var builder = pythonProcess(executable, work, manifest.toString());
        Process started;
        synchronized (this) {
            check();
            try {
                started = builder.start();
            } catch (IOException e) {
                throw new IOException("Could not start Python. Select the interpreter for this model. " + e.getMessage(), e);
            }
            process = started;
        }
        try {
            try (var reader = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null && !cancelled; )
                    log(line);
            }
            int code = started.waitFor();
            check();
            if (code != 0)
                throw new IOException("Python exited with code " + code + ". See the log above.");
        } finally {
            synchronized (this) {
                if (started.isAlive())
                    terminate(started);
                process = null;
            }
        }
    }

    static ProcessBuilder pythonProcess(String executable, Path work, String argument) throws IOException {
        var script = work.resolve("backend.py");
        try (var source = Job.class.getResourceAsStream("backend.py")) {
            if (source == null)
                throw new IOException("The Python backend is missing from the extension JAR.");
            Files.copy(source, script);
        }
        var builder = new ProcessBuilder(executable, "-u", script.toString(), argument);
        builder.directory(work.toFile()).redirectErrorStream(true);
        var env = builder.environment();
        env.put("PYTHONIOENCODING", "utf-8");
        env.put("PYTHONUNBUFFERED", "1");
        var python = Path.of(executable).toAbsolutePath().getParent();
        if (System.getProperty("os.name").startsWith("Windows") && Path.of(executable).getParent() != null) {
            var prefix = python.getFileName().toString().equalsIgnoreCase("Scripts") ? python.getParent() : python;
            var entries = List.of(python.toString(), prefix.resolve("Library/bin").toString(),
                    prefix.resolve("Scripts").toString(), env.getOrDefault("PATH", ""));
            env.put("PATH", String.join(java.io.File.pathSeparator, entries));
        }
        return builder;
    }

    static void cleanup(Path directory, Consumer<String> log) {
        try (var files = Files.walk(directory)) {
            for (var path : files.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        } catch (IOException e) {
            log.accept("Could not remove temporary files at " + directory);
        }
    }

    void apply(Runnable operation) throws Exception {
        check();
        var result = new java.util.concurrent.FutureTask<Void>(() -> {
            check();
            operation.run();
            return null;
        });
        if (headless) result.run(); else Platform.runLater(result);
        try {
            result.get();
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof Exception exception)
                throw exception;
            if (e.getCause() instanceof Error error)
                throw error;
            throw e;
        }
    }
}
