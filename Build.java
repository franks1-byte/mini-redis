import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/** Builds the project with only a JDK: "java Build.java" makes the jar, "java Build.java test" runs the tests. */
public class Build {
    private static final Path OUT = Path.of("out");

    public static void main(String[] args) throws Exception {
        boolean test = args.length > 0 && args[0].equals("test");
        Path classes = OUT.resolve("classes");
        compile(Path.of("src/main/java"), classes, null);
        Path jar = OUT.resolve("mini-redis.jar");
        pack(classes, jar);
        System.out.println("Built " + jar);
        if (test) {
            Path tests = OUT.resolve("test-classes");
            compile(Path.of("src/test/java"), tests, classes);
            String path = classes + System.getProperty("path.separator") + tests;
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            System.exit(new ProcessBuilder(java, "-cp", path, "miniredis.AllTests").inheritIO().start().waitFor());
        }
    }

    private static void compile(Path source, Path target, Path classpath) throws IOException {
        if (Files.exists(target)) {
            try (Stream<Path> old = Files.walk(target)) {
                for (Path path : old.sorted((a, b) -> b.compareTo(a)).toList()) {
                    Files.delete(path);
                }
            }
        }
        Files.createDirectories(target);
        List<String> options = new ArrayList<>(
                List.of("--release", "21", "-encoding", "UTF-8", "-Xlint:all,-serial,-try", "-d", target.toString()));
        if (classpath != null) {
            options.addAll(List.of("-cp", classpath.toString()));
        }
        try (Stream<Path> files = Files.walk(source)) {
            files.map(Path::toString).filter(name -> name.endsWith(".java")).forEach(options::add);
        }
        if (ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(new String[0])) != 0) {
            System.exit(1);
        }
    }

    private static void pack(Path classes, Path jar) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "miniredis.Main");
        try (OutputStream file = Files.newOutputStream(jar);
                JarOutputStream out = new JarOutputStream(file, manifest);
                Stream<Path> files = Files.walk(classes)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(path).toString().replace('\\', '/')));
                Files.copy(path, out);
            }
        }
    }
}
