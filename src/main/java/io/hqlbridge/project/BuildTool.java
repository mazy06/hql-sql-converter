package io.hqlbridge.project;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.*;

/** Works out the compiled classes and the dependencies of a project, whatever built it. */
public final class BuildTool {
    /** roots: where entities are looked for; classpath: everything needed to load them. */
    public record Layout(List<Path> roots, List<Path> classpath, Path temp) {}

    public static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");

    private final Path jdk;
    private final boolean compile;
    private final Consumer<String> log;

    public BuildTool(Path jdk, boolean compile, Consumer<String> log) {
        this.jdk = jdk;
        this.compile = compile;
        this.log = log;
    }

    public Layout resolve(Path project) throws IOException, InterruptedException {
        Path p = project.toAbsolutePath().normalize();
        if (Files.isRegularFile(p) && p.toString().matches("(?i).*\\.(jar|war)")) return archive(p);
        if (!Files.isDirectory(p)) throw new IOException("Dossier ou archive introuvable : " + p);
        if (Files.exists(p.resolve("pom.xml"))) return maven(p);
        if (Stream.of("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts").anyMatch(f -> Files.exists(p.resolve(f)))) return gradle(p);
        throw new IOException("Ni pom.xml ni build.gradle dans ce dossier. Choisis la racine du projet, ou un JAR/WAR Spring Boot.");
    }

    private Layout maven(Path dir) throws IOException, InterruptedException {
        Path out = temp();
        // A pom-relative name would write into the project; one absolute file with append keeps it clean.
        Path file = out.resolve("classpath.txt");
        List<String> cmd = new ArrayList<>(command(dir, "mvnw", "mvn"));
        cmd.addAll(List.of("-B", "-q", "-DskipTests"));
        if (compile) cmd.add("compile");
        cmd.addAll(List.of("org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath", "-Dmdep.outputFile=" + file, "-Dmdep.appendOutput=true", "-Dmdep.pathSeparator=|"));
        run(cmd, dir);
        Set<Path> roots = new LinkedHashSet<>(), cp = new LinkedHashSet<>();
        modules(dir, roots);
        if (Files.exists(file)) for (String s : Files.readString(file).split("[|\\r\\n]+")) if (!s.isBlank()) cp.add(Path.of(s.trim()));
        return layout(roots, cp, out);
    }

    private static void modules(Path dir, Set<Path> roots) throws IOException {
        Path classes = dir.resolve("target/classes");
        if (Files.isDirectory(classes)) roots.add(classes);
        try (Stream<Path> children = Files.list(dir)) {
            for (Path c : (Iterable<Path>) children.filter(Files::isDirectory)::iterator) {
                String n = c.getFileName().toString();
                if (!n.startsWith(".") && !n.equals("target") && !n.equals("src") && !n.equals("node_modules")
                        && Files.exists(c.resolve("pom.xml"))) modules(c, roots);
            }
        }
    }

    private Layout gradle(Path dir) throws IOException, InterruptedException {
        Path out = temp();
        Path script = out.resolve("init.gradle");
        Files.writeString(script, """
            def target = new File(System.getProperty('hqlbridge.out'))
            allprojects { prj ->
              prj.plugins.withId('java') {
                prj.tasks.register('hqlBridgeClasspath') { t ->
                  def main = prj.extensions.getByName('sourceSets').getByName('main')
                  def jars = main.compileClasspath + main.runtimeClasspath
                  if (System.getProperty('hqlbridge.compile') == 'true') t.dependsOn(jars)
                  t.outputs.upToDateWhen { false }
                  t.doLast {
                    def name = prj.path.replace(':', '_')
                    new File(target, name + '.roots').setText(main.output.files*.absolutePath.join('\\n'), 'UTF-8')
                    new File(target, name + '.cp').setText(jars.files*.absolutePath.join('\\n'), 'UTF-8')
                  }
                }
              }
            }
            """);
        List<String> cmd = new ArrayList<>(command(dir, "gradlew", "gradle"));
        cmd.addAll(List.of("-q", "--init-script", script.toString(), "-Dhqlbridge.out=" + out, "-Dhqlbridge.compile=" + compile, "-Dorg.gradle.configuration-cache=false", "hqlBridgeClasspath"));
        run(cmd, dir);
        Set<Path> roots = new LinkedHashSet<>(), cp = new LinkedHashSet<>();
        try (Stream<Path> files = Files.list(out)) {
            for (Path f : (Iterable<Path>) files.sorted()::iterator) {
                String n = f.getFileName().toString();
                if (!n.endsWith(".roots") && !n.endsWith(".cp")) continue;
                for (String s : Files.readAllLines(f)) if (!s.isBlank()) (n.endsWith(".roots") ? roots : cp).add(Path.of(s));
            }
        }
        return layout(roots, cp, out);
    }

    private Layout archive(Path file) throws IOException {
        Path out = temp();
        log.accept("Lecture de " + file.getFileName() + "…");
        Set<Path> roots = new LinkedHashSet<>(), cp = new LinkedHashSet<>();
        Path classes = out.resolve("classes");
        boolean nested = false;
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.isDirectory()) continue;
                String n = e.getName();
                Path target = null;
                if (n.matches("(BOOT-INF|WEB-INF)/classes/.*")) target = classes.resolve(n.substring(n.indexOf("classes/") + 8));
                else if (n.matches("(BOOT-INF|WEB-INF)/lib[^/]*/[^/]+\\.jar")) target = out.resolve("lib").resolve(n.substring(n.lastIndexOf('/') + 1));
                if (target == null) continue;
                target = target.normalize();
                if (!target.startsWith(out)) throw new IOException("Archive invalide : " + n);
                Files.createDirectories(target.getParent());
                Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                nested = true;
                if (n.endsWith(".jar")) cp.add(target);
            }
        }
        if (nested) {
            roots.add(classes);
            // Entities may live in a sibling module packaged as a JAR.
            for (Path jar : cp) if (holdsEntities(jar)) roots.add(jar);
        } else { roots.add(file); cp.add(file); }
        return layout(roots, cp, out);
    }

    private static boolean holdsEntities(Path jar) {
        if (jar.getFileName().toString().matches("(hibernate|spring|jakarta|javax|eclipselink|byte-buddy).*")) return false;
        try (ZipFile z = new ZipFile(jar.toFile())) {
            for (ZipEntry e : Collections.list(z.entries())) {
                if (!e.getName().endsWith(".class")) continue;
                try (InputStream in = z.getInputStream(e)) {
                    String s = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                    if (s.contains("Ljakarta/persistence/Entity;") || s.contains("Ljavax/persistence/Entity;")) return true;
                }
            }
        } catch (IOException ignored) { }
        return false;
    }

    private static Layout layout(Set<Path> roots, Set<Path> cp, Path temp) throws IOException {
        roots.removeIf(r -> !Files.exists(r));
        if (roots.isEmpty()) throw new IOException("Aucune classe compilée trouvée. Active « Compiler avant de charger ».");
        Set<Path> all = new LinkedHashSet<>(roots);
        for (Path p : cp) if (Files.exists(p)) all.add(p);
        return new Layout(List.copyOf(roots), List.copyOf(all), temp);
    }

    private static Path temp() throws IOException { return Files.createTempDirectory("hql-bridge-"); }

    // ---- process --------------------------------------------------------------------------

    private List<String> command(Path dir, String wrapper, String tool) throws IOException {
        for (Path d = dir; d != null; d = d.getParent()) {
            Path w = d.resolve(WINDOWS ? wrapper + (wrapper.equals("mvnw") ? ".cmd" : ".bat") : wrapper);
            boolean complete = wrapper.equals("mvnw") ? Files.isDirectory(d.resolve(".mvn/wrapper")) : Files.isDirectory(d.resolve("gradle/wrapper"));
            if (Files.isRegularFile(w) && complete) return WINDOWS ? List.of("cmd.exe", "/c", w.toString()) : List.of("/bin/sh", w.toString());
            if (Files.exists(d.resolve(".git"))) break;
        }
        // Apps started from Finder do not inherit the shell PATH.
        String home = System.getProperty("user.home");
        List<String> dirs = new ArrayList<>(List.of(Objects.requireNonNullElse(System.getenv("PATH"), "").split(File.pathSeparator)));
        dirs.addAll(List.of("/opt/homebrew/bin", "/usr/local/bin", home + "/.sdkman/candidates/" + (tool.equals("mvn") ? "maven" : "gradle") + "/current/bin", home + "/scoop/shims", "C:/ProgramData/chocolatey/bin"));
        for (String d : dirs) {
            for (String ext : WINDOWS ? List.of(".cmd", ".bat", ".exe") : List.of("")) {
                if (d.isBlank()) continue;
                try {
                    Path exe = Path.of(d.replace("\"", ""), tool + ext);
                    if (Files.isRegularFile(exe)) return WINDOWS ? List.of("cmd.exe", "/c", exe.toString()) : List.of(exe.toString());
                } catch (InvalidPathException ignored) { }
            }
        }
        throw new IOException("« " + tool + " » est introuvable et le projet n'a pas de wrapper " + wrapper + ". Installe-le, ou charge le JAR/WAR du projet.");
    }

    private void run(List<String> cmd, Path dir) throws IOException, InterruptedException {
        log.accept("Analyse du projet avec " + (cmd.toString().contains("mvn") ? "Maven" : "Gradle") + "…");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        if (jdk != null) pb.environment().put("JAVA_HOME", jdk.toString());
        Process p = pb.start();
        p.getOutputStream().close();
        Deque<String> tail = new ArrayDeque<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), Charset.defaultCharset()))) {
            for (String line; (line = r.readLine()) != null; ) {
                tail.add(line);
                if (tail.size() > 60) tail.removeFirst();
            }
        }
        if (p.waitFor() != 0) {
            List<String> errors = tail.stream().filter(l -> l.contains("ERROR") || l.contains("error:") || l.contains("wrong")).limit(12).toList();
            throw new IOException("La compilation du projet a échoué :\n" + String.join("\n", errors.isEmpty() ? tail : errors));
        }
    }
}
