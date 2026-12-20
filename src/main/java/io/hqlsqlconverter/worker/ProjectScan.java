package io.hqlsqlconverter.worker;

import java.io.*;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;
import java.util.zip.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Finds mapped classes, repository queries and Hibernate settings under the project's output folders. */
final class ProjectScan {
    final Set<String> mapped = new LinkedHashSet<>();
    final Set<String> packages = new LinkedHashSet<>();
    final Set<String> queryHolders = new LinkedHashSet<>();
    /** Interfaces with methods such as findByName. */
    private final Set<String> derived = new LinkedHashSet<>();
    private static final Pattern DERIVED = Pattern.compile("(find|read|get|query|search|stream|count|exists|delete|remove)\\w*By\\p{Lu}");
    final List<Path> mappingFiles = new ArrayList<>();
    final Map<String, String> settings = new LinkedHashMap<>();
    final List<String> warnings = new ArrayList<>();

    private static final String[] MAPPED = {"Entity;", "Embeddable;", "MappedSuperclass;", "Converter;"};

    ProjectScan(List<Path> roots, ClassLoader cl) throws IOException {
        for (Path root : roots) {
            if (Files.isDirectory(root)) {
                try (Stream<Path> files = Files.walk(root)) {
                    for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                        String rel = root.relativize(f).toString().replace('\\', '/');
                        if (rel.endsWith(".class")) inspect(rel, Files.readAllBytes(f));
                        else if (rel.endsWith(".hbm.xml") || rel.endsWith("orm.xml")) mappingFiles.add(f);
                    }
                }
            } else if (Files.isRegularFile(root)) {
                try (ZipFile zip = new ZipFile(root.toFile())) {
                    for (ZipEntry e : Collections.list(zip.entries())) {
                        if (!e.getName().endsWith(".class") || e.getName().startsWith("META-INF/")) continue;
                        try (InputStream in = zip.getInputStream(e)) { inspect(e.getName(), in.readAllBytes()); }
                    }
                }
            }
        }
        for (Path root : roots) if (Files.isDirectory(root)) readSettings(root, cl);
    }

    private void inspect(String path, byte[] bytes) {
        if (path.endsWith("module-info.class")) return;
        String pool = new String(bytes, StandardCharsets.ISO_8859_1);
        String name = path.substring(0, path.length() - 6).replace('/', '.');
        if (name.endsWith("package-info")) {
            if (pool.contains("Lorg/hibernate/annotations/")) packages.add(name.substring(0, Math.max(0, name.length() - 13)));
            return;
        }
        for (String m : MAPPED) {
            if (pool.contains("Ljakarta/persistence/" + m) || pool.contains("Ljavax/persistence/" + m)) { mapped.add(name); break; }
        }
        if (pool.contains("persistence/NamedQuer") || pool.contains("Lorg/hibernate/annotations/NamedQuer")
                || pool.contains("Lorg/springframework/data/jpa/repository/Query;") || pool.contains("Lorg/springframework/data/jpa/repository/NativeQuery;")) queryHolders.add(name);
        // Only an interface has no constructor.
        if (!pool.contains("<init>") && DERIVED.matcher(pool).find()) derived.add(name);
    }

    // ---- settings -------------------------------------------------------------------------

    private void readSettings(Path root, ClassLoader cl) {
        Map<String, String> raw = new LinkedHashMap<>();
        for (String dir : List.of("", "config/")) {
            for (String name : List.of("application.properties", "application.yml", "application.yaml")) {
                Path f = root.resolve(dir + name);
                if (!Files.isRegularFile(f)) continue;
                try {
                    if (name.endsWith(".properties")) {
                        Properties p = new Properties();
                        try (Reader r = Files.newBufferedReader(f)) { p.load(r); }
                        p.forEach((k, v) -> raw.put(k.toString(), v.toString()));
                    } else readYaml(f, cl, raw);
                } catch (Exception | LinkageError e) { warnings.add("Configuration ignorée : " + name + " (" + e.getMessage() + ")"); }
            }
        }
        raw.replaceAll((k, v) -> resolve(v));
        raw.forEach((k, v) -> {
            for (String prefix : List.of("spring.jpa.properties.", "jpa.default.properties.")) if (k.startsWith(prefix)) keep(k.substring(prefix.length()), v);
        });
        alias(raw, "spring.jpa.hibernate.naming.physical-strategy", "hibernate.physical_naming_strategy");
        alias(raw, "spring.jpa.hibernate.naming.implicit-strategy", "hibernate.implicit_naming_strategy");
        alias(raw, "quarkus.hibernate-orm.physical-naming-strategy", "hibernate.physical_naming_strategy");
        alias(raw, "quarkus.hibernate-orm.implicit-naming-strategy", "hibernate.implicit_naming_strategy");
        alias(raw, "spring.datasource.url", "url");
        alias(raw, "quarkus.datasource.jdbc.url", "url");
        alias(raw, "quarkus.datasource.db-kind", "url");
        for (String xml : List.of("META-INF/persistence.xml", "hibernate.cfg.xml")) {
            Path f = root.resolve(xml);
            if (Files.isRegularFile(f)) readXml(f);
        }
    }

    private void alias(Map<String, String> raw, String from, String to) {
        if (raw.get(from) != null && !raw.get(from).isBlank()) settings.put(to, raw.get(from));
    }

    /** Only settings that change names or generated SQL are used; connection secrets are never kept. */
    private void keep(String key, String value) {
        if (key.matches("hibernate\\.(dialect|physical_naming_strategy|implicit_naming_strategy|default_schema|default_catalog"
                + "|globally_quoted_identifiers.*|auto_quote_keyword|keyword_auto_quoting_enabled|type\\..*|timezone.*|jdbc\\.time_zone|max_fetch_depth|query\\..*|jpa\\.compliance.*"
                + "|boolean.*|use_nationalized_character_data|id\\.new_generator_mappings|discriminator.*|metadata_builder_contributor|function_contributor)")) settings.put(key, value);
    }

    private static String resolve(String v) {
        Matcher m = Pattern.compile("\\$\\{([^${}]*)}").matcher(v);
        while (m.find()) {
            int colon = m.group(1).indexOf(':');
            v = v.substring(0, m.start()) + (colon < 0 ? "" : m.group(1).substring(colon + 1)) + v.substring(m.end());
            m = Pattern.compile("\\$\\{([^${}]*)}").matcher(v);
        }
        return v;
    }

    private void readYaml(Path f, ClassLoader cl, Map<String, String> out) throws Exception {
        Class<?> yaml = R.find(cl, "org.yaml.snakeyaml.Yaml");
        if (yaml == null) { warnings.add("application.yml ignoré : SnakeYAML absent du projet"); return; }
        Object docs = R.call(yaml.getConstructor().newInstance(), "loadAll", Files.readString(f));
        boolean first = true;
        for (Object doc : (Iterable<?>) docs) {
            Map<String, String> flat = new LinkedHashMap<>();
            flatten("", doc, flat);
            boolean profile = flat.keySet().stream().anyMatch(k -> k.startsWith("spring.config.activate") || k.equals("spring.profiles"));
            if (first || !profile) out.putAll(flat);
            first = false;
        }
    }

    private static void flatten(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> m) m.forEach((k, v) -> flatten(prefix.isEmpty() ? String.valueOf(k) : prefix + "." + k, v, out));
        else if (node != null && !(node instanceof Collection)) out.put(prefix, node.toString());
    }

    private void readXml(Path f) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            Document doc = factory.newDocumentBuilder().parse(f.toFile());
            NodeList nodes = doc.getElementsByTagName("property");
            for (int i = 0; i < nodes.getLength(); i++) {
                Element e = (Element) nodes.item(i);
                String k = e.getAttribute("name"), v = resolve(e.hasAttribute("value") ? e.getAttribute("value") : e.getTextContent().trim());
                if (k.endsWith("jdbc.url") || k.endsWith("connection.url")) settings.put("url", v);
                keep(k.startsWith("hibernate.") ? k : "hibernate." + k, v);
            }
        } catch (Exception e) { warnings.add("Configuration ignorée : " + f.getFileName() + " (" + e.getMessage() + ")"); }
    }

    // ---- queries --------------------------------------------------------------------------

    List<Map<String, Object>> queries(ClassLoader cl) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (R.find(cl, "org.springframework.data.repository.query.parser.PartTree") != null) for (String name : derived) derived(out, name, cl);
        for (String name : queryHolders) {
            try {
                Class<?> type = Class.forName(name, false, cl);
                String entity = type.isInterface() ? repositoryEntity(type) : null;
                for (Method m : type.getDeclaredMethods()) {
                    for (Annotation a : m.getAnnotations()) {
                        String an = a.annotationType().getName();
                        if (!an.equals("org.springframework.data.jpa.repository.Query") && !an.equals("org.springframework.data.jpa.repository.NativeQuery")) continue;
                        Object text = R.call(a, "value");
                        if (text == null || text.toString().isBlank()) continue;
                        Object nat = an.endsWith("NativeQuery") ? (Object) true : R.tryCall(a, "nativeQuery");
                        add(out, type.getSimpleName() + "." + m.getName(), text.toString(), Boolean.TRUE.equals(nat), entity);
                    }
                }
                for (Annotation a : type.getAnnotations()) named(out, type, a);
            } catch (Exception | LinkageError e) { warnings.add("Requêtes ignorées dans " + name + " : " + e); }
        }
        out.sort(Comparator.comparing(q -> q.get("label").toString()));
        return out;
    }

    private void derived(List<Map<String, Object>> out, String name, ClassLoader cl) {
        try {
            Class<?> type = Class.forName(name, false, cl), entity = repositoryClass(type);
            if (entity == null) return;
            for (Method m : type.getDeclaredMethods()) {
                if (!DerivedQuery.candidate(m)) continue;
                try {
                    DerivedQuery.Hql hql = DerivedQuery.hql(m, entity, cl);
                    add(out, type.getSimpleName() + "." + m.getName() + (m.getName().matches("(delete|remove).*") ? " (lecture avant suppression)" : ""), hql.text(), false, entity.getSimpleName());
                    out.get(out.size() - 1).put("limit", hql.limit());
                }
                catch (Exception | LinkageError e) {
                    Throwable t = e instanceof InvocationTargetException x && x.getCause() != null ? x.getCause() : e;
                    warnings.add("Méthode ignorée : " + type.getSimpleName() + "." + m.getName() + " (" + String.valueOf(t.getMessage()).lines().findFirst().orElse("") + ")");
                }
            }
        } catch (Exception | LinkageError e) { /* not a repository that can be loaded */ }
    }

    private static void named(List<Map<String, Object>> out, Class<?> type, Annotation a) throws Exception {
        String n = a.annotationType().getSimpleName();
        if (n.equals("NamedQueries") || n.equals("NamedNativeQueries")) {
            for (Object child : (Object[]) R.call(a, "value")) named(out, type, (Annotation) child);
        } else if (n.equals("NamedQuery") || n.equals("NamedNativeQuery")) {
            add(out, type.getSimpleName() + " « " + R.call(a, "name") + " »", R.call(a, "query").toString(), n.equals("NamedNativeQuery"), type.getSimpleName());
        }
    }

    private static void add(List<Map<String, Object>> out, String label, String text, boolean nat, String entity) {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("label", label);
        q.put("query", text.strip());
        q.put("native", nat);
        q.put("entity", entity);
        out.add(q);
    }

    private static String repositoryEntity(Class<?> type) { Class<?> c = repositoryClass(type); return c == null ? null : c.getSimpleName(); }

    private static Class<?> repositoryClass(Class<?> type) {
        for (Type t : type.getGenericInterfaces()) {
            if (t instanceof ParameterizedType p && p.getActualTypeArguments()[0] instanceof Class<?> c && !c.isInterface()) return c;
            if (t instanceof Class<?> c) { Class<?> e = repositoryClass(c); if (e != null) return e; }
        }
        return null;
    }
}
