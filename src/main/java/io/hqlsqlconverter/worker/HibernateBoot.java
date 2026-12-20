package io.hqlsqlconverter.worker;

import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;

/** Starts the project's own Hibernate, with no database and no Spring context. */
final class HibernateBoot {
    final Object metadata;
    final Object sessionFactory;
    final FakeJdbc jdbc = new FakeJdbc();
    final String version;
    final String db;
    final List<String> warnings;

    HibernateBoot(ProjectScan scan, String requestedDb, Map<String, String> overrides, ClassLoader cl) throws Exception {
        warnings = scan.warnings;
        Class<?> versionClass = R.find(cl, "org.hibernate.Version");
        if (versionClass == null) throw new IllegalStateException("Hibernate est introuvable dans le classpath du projet.");
        version = R.callStatic(versionClass, "getVersionString").toString();
        int major = Integer.parseInt(version.substring(0, version.indexOf('.')));

        Map<String, Object> cfg = new HashMap<>(scan.settings);
        String url = String.valueOf(cfg.remove("url"));
        cfg.putAll(overrides);
        String declared = String.valueOf(cfg.get("hibernate.dialect"));
        db = requestedDb != null ? requestedDb : detect(url, declared);
        boolean usable = requestedDb == null && cfg.get("hibernate.dialect") != null && R.find(cl, declared) != null;
        if (!usable) cfg.put("hibernate.dialect", dialect(cl, db, major));

        if (!cfg.containsKey("hibernate.physical_naming_strategy") && R.find(cl, "org.springframework.boot.SpringApplication") != null) {
            put(cfg, "hibernate.physical_naming_strategy", R.find(cl, "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy",
                    "org.springframework.boot.orm.jpa.hibernate.SpringPhysicalNamingStrategy"));
        }
        if (!cfg.containsKey("hibernate.implicit_naming_strategy")) {
            put(cfg, "hibernate.implicit_naming_strategy", R.find(cl, "org.springframework.boot.orm.jpa.hibernate.SpringImplicitNamingStrategy",
                    "org.springframework.boot.hibernate.SpringImplicitNamingStrategy"));
        }
        cfg.put("hibernate.connection.datasource", jdbc.dataSource());
        cfg.put("hibernate.boot.allow_jdbc_metadata_access", "false");
        cfg.put("hibernate.temp.use_jdbc_metadata_defaults", "false");
        cfg.put("hibernate.hbm2ddl.auto", "none");
        cfg.put("hibernate.cache.use_second_level_cache", "false");
        cfg.put("hibernate.cache.use_query_cache", "false");
        cfg.put("hibernate.query.startup_check", "false");
        cfg.put("hibernate.query.in_clause_parameter_padding", "false");
        cfg.put("hibernate.integration.envers.enabled", "false");
        cfg.put("hibernate.search.enabled", "false");
        cfg.put("javax.persistence.validation.mode", "none");
        cfg.put("jakarta.persistence.validation.mode", "none");
        Class<?> container = R.find(cl, "org.hibernate.resource.beans.container.spi.BeanContainer");
        if (container != null) cfg.put("hibernate.resource.beans.container", beanContainer(container, cl));

        Object builder = R.find(cl, "org.hibernate.boot.registry.StandardServiceRegistryBuilder").getConstructor().newInstance();
        R.call(builder, "applySettings", cfg);
        Object registry = R.call(builder, "build");
        Object sources = R.find(cl, "org.hibernate.boot.MetadataSources").getConstructor(R.find(cl, "org.hibernate.service.ServiceRegistry")).newInstance(registry);
        for (String p : scan.packages) {
            try { R.call(sources, "addPackage", p); } catch (Exception | LinkageError e) { warnings.add("Package ignoré : " + p); }
        }
        for (String name : scan.mapped) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                if (isMapped(c)) R.call(sources, "addAnnotatedClass", c);
            } catch (Exception | LinkageError e) { warnings.add("Classe ignorée : " + name + " (" + e + ")"); }
        }
        for (Path f : scan.mappingFiles) R.call(sources, "addFile", f.toFile());
        metadata = R.call(sources, "buildMetadata");
        sessionFactory = R.call(metadata, "buildSessionFactory");
    }

    private static boolean isMapped(Class<?> c) {
        for (var a : c.getDeclaredAnnotations()) {
            String n = a.annotationType().getName();
            if (n.matches("(jakarta|javax)\\.persistence\\.(Entity|Embeddable|MappedSuperclass|Converter)")) return true;
        }
        return false;
    }

    private static void put(Map<String, Object> cfg, String key, Class<?> c) { if (c != null) cfg.put(key, c.getName()); }

    /** Converters often need Spring beans: create them without running their constructor when necessary. */
    private static Object beanContainer(Class<?> type, ClassLoader cl) {
        Class<?> contained = R.find(cl, "org.hibernate.resource.beans.container.spi.ContainedBean");
        return Proxy.newProxyInstance(cl, new Class<?>[]{type}, (p, m, a) -> {
            if (!m.getName().equals("getBean")) return FakeJdbc.fallback(p, m, a);
            Class<?> beanClass = a[0] instanceof Class<?> c ? c : (Class<?>) a[1];
            Object[] holder = new Object[1];
            return Proxy.newProxyInstance(cl, new Class<?>[]{contained}, (p2, m2, a2) -> switch (m2.getName()) {
                case "getBeanInstance" -> holder[0] == null ? holder[0] = instantiate(beanClass) : holder[0];
                case "getBeanClass" -> beanClass;
                default -> FakeJdbc.fallback(p2, m2, a2);
            });
        });
    }

    private static Object instantiate(Class<?> c) throws Exception {
        try {
            Constructor<?> k = c.getDeclaredConstructor();
            k.setAccessible(true);
            return k.newInstance();
        } catch (ReflectiveOperationException e) {
            Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return ((sun.misc.Unsafe) f.get(null)).allocateInstance(c);
        }
    }

    private static String detect(String url, String dialect) {
        String s = (url + " " + dialect).toLowerCase(Locale.ROOT);
        for (String d : List.of("postgres", "mariadb", "mysql", "oracle", "sqlserver", "mssql")) {
            if (s.contains(d)) return d.equals("postgres") ? "postgresql" : d.equals("mssql") ? "sqlserver" : d;
        }
        return s.contains("h2") ? "h2" : "postgresql";
    }

    private static String dialect(ClassLoader cl, String db, int major) {
        List<String> names = switch (db) {
            case "mysql" -> major >= 6 ? List.of("MySQLDialect") : List.of("MySQL8Dialect", "MySQL57Dialect", "MySQL5InnoDBDialect");
            case "mariadb" -> major >= 6 ? List.of("MariaDBDialect") : List.of("MariaDB103Dialect", "MariaDB53Dialect", "MySQL5InnoDBDialect");
            case "oracle" -> major >= 6 ? List.of("OracleDialect") : List.of("Oracle12cDialect", "Oracle10gDialect");
            case "sqlserver" -> major >= 6 ? List.of("SQLServerDialect") : List.of("SQLServer2012Dialect", "SQLServer2008Dialect");
            case "h2" -> List.of("H2Dialect");
            default -> major >= 6 ? List.of("PostgreSQLDialect") : List.of("PostgreSQL10Dialect", "PostgreSQL95Dialect", "PostgreSQL94Dialect", "PostgreSQL9Dialect");
        };
        Class<?> c = R.find(cl, names.stream().map(n -> "org.hibernate.dialect." + n).toArray(String[]::new));
        if (c == null) throw new IllegalStateException("Aucun dialecte Hibernate trouvé pour " + db);
        return c.getName();
    }
}
