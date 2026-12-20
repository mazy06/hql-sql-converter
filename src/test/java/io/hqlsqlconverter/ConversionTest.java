package io.hqlsqlconverter;

import static org.junit.jupiter.api.Assertions.*;

import io.hqlsqlconverter.project.Project;
import io.hqlsqlconverter.sql.Format;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Loads real sample projects (needs Maven, Gradle and, the first time, the network). */
class ConversionTest {
    private static final Map<String, Project> LOADED = new HashMap<>();

    private static Project project(String name) throws Exception {
        if (!LOADED.containsKey(name)) LOADED.put(name, Project.load(new Project.Options(Path.of("src/test/fixtures", name), null, null, true, Map.of()), s -> {}));
        return LOADED.get(name);
    }

    @AfterAll static void closeAll() { LOADED.values().forEach(Project::close); }

    @SuppressWarnings("unchecked")
    private static String sql(Project p, Project.Request r) throws Exception { return String.join(";", (List<String>) p.toSql(r).get("sql")); }

    private static String hql(Project p, String sql) {
        Project.Back b = p.toHql(sql);
        assertNull(b.error(), b.hql());
        return b.hql().replaceAll("\\s+", " ");
    }

    private static void contains(String text, String part) { assertTrue(text.contains(part), () -> "« " + part + " » absent de : " + text); }

    @ParameterizedTest @ValueSource(strings = {"hibernate5-gradle", "hibernate6-spring", "hibernate7-multimodule"})
    void hqlToSql(String name) throws Exception {
        Project p = project(name);
        assertEquals(6, p.entities().size());
        assertEquals("postgresql", p.db());
        String q = "select o from PurchaseOrder o join o.customer c where c.status = :status and o.priority = :prio and o.orderedOn > :since and o.id in (:ids) and c.fullName = :name";

        String empty = sql(p, new Project.Request(q));
        for (String s : List.of("status=:status", "priority=:prio", "ordered_on>:since", "in (:ids)", "full_name=:name")) contains(empty, s);

        String full = sql(p, new Project.Request(q, null, Map.of("status", "active", "prio", "HIGH", "since", "2024-05-01", "ids", "1, 2", "name", "O'Neil"),
                Map.of("tenantFilter", Map.of("tenantId", "42")), null, 10, null));
        for (String s : List.of("status='ACTIVE'", "priority='H'", "date '2024-05-01'", "'O''Neil'", "tenant_id = 42", "10")) contains(full, s);
        assertTrue(full.replace(" ", "").contains("in(1,2)"), full);
        contains(sql(p, new Project.Request("select c from Customer c where c.fullName like %:n%", null, Map.of("n", "bob"), Map.of(), null, null, null)), "'%bob%'");
    }

    @ParameterizedTest @ValueSource(strings = {"hibernate5-gradle", "hibernate6-spring", "hibernate7-multimodule"})
    void sqlToHql(String name) throws Exception {
        Project p = project(name);
        String basic = hql(p, "SELECT o.* FROM orders o JOIN customer c ON c.id = o.customer_id WHERE c.status = 'ACTIVE' AND o.priority = 'H' AND o.ordered_on >= '2024-01-01' ORDER BY o.total DESC");
        contains(basic, "select o from PurchaseOrder o join o.customer c where");
        contains(basic, "Status.ACTIVE");
        contains(basic, "shop.model.Priority.HIGH");
        contains(hql(p, "select c.full_name, sum(o.total) from customer c left join orders o on o.customer_id = c.id and o.total > 10 group by c.full_name"), "left join c.orders o on o.total > 10");
        contains(hql(p, "select p.label from orders o join order_product op on op.order_id = o.id join product p on p.id = op.product_id where o.customer_id = $1"), "join o.products p where o.customer.id = ?1");
        contains(hql(p, "select * from payment p where p.kind = 'CARD' and p.last_digits = '4242'"), "type(p) = CardPayment and treat(p as CardPayment).lastDigits = '4242'");
        contains(hql(p, "select c.id from customer c join customer_tags t on t.customer_id = c.id where t.tag = 'x' and c.zip like '06%'"), "join c.tags t where t = 'x' and c.address.postalCode like '06%'");
        contains(hql(p, "update customer set status = 'BLOCKED', vip = false where id = 5"), "c.vip = false where c.id = 5");
        contains(hql(p, "select id from customer where created_at > '2024-01-01'"), "c.createdAt > ");
    }

    @ParameterizedTest @ValueSource(strings = {"hibernate5-gradle", "hibernate6-spring", "hibernate7-multimodule"})
    void roundTripKeepsTheQuery(String name) throws Exception {
        Project p = project(name);
        String first = sql(p, new Project.Request("select o from PurchaseOrder o join o.customer c where c.vip = true and o.total > 5"));
        String back = hql(p, first);
        assertTrue(back.matches("select (\\w+) from PurchaseOrder \\1 join \\1\\.customer (\\w+) where \\2\\.vip = true and \\1\\.total > 5"), back);
        assertEquals(first, sql(p, new Project.Request(back)));
    }

    @Test void limitFollowsTheHibernateVersion() throws Exception {
        contains(hql(project("hibernate6-spring"), "select id from customer order by id limit 5"), "limit 5");
        Project.Back old = project("hibernate5-gradle").toHql("select id from customer order by id limit 5");
        assertFalse(old.hql().contains("limit"));
        contains(old.notes().toString(), "setMaxResults(5)");
        contains(old.check(), "limit");
    }

    @Test void unknownTablesAndBadQueriesAreReported() throws Exception {
        Project p = project("hibernate6-spring");
        Project.Back b = p.toHql("select x.id from nowhere x");
        assertNotNull(b.error());
        contains(b.notes().toString(), "nowhere");
        assertThrows(java.io.IOException.class, () -> p.toSql(new Project.Request("select z from Nope z")));
        assertNotNull(p.toSql(new Project.Request("select c from Customer c")), "le processus doit survivre à une erreur");
    }

    @Test void repositoryQueriesAreListed() throws Exception {
        List<Map<String, Object>> q = project("hibernate7-multimodule").queries();
        assertEquals(10, q.size());
        var own = q.stream().filter(x -> x.get("label").equals("OrderRepository.findByStatus")).findFirst().orElseThrow();
        contains(sql(project("hibernate7-multimodule"), new Project.Request(own.get("query").toString(), own.get("entity").toString(), Map.of(), Map.of(), null, null, null)), "in (:ids)");
    }

    @ParameterizedTest @ValueSource(strings = {"hibernate6-spring", "hibernate7-multimodule"})
    void springDataMethodsBecomeHql(String name) throws Exception {
        Project p = project(name);
        Map<String, String> expected = Map.of(
            "findByCustomerStatusAndTotalGreaterThanOrderByOrderedOnDesc", "select p from PurchaseOrder p left join p.customer customer where customer.status = :status and p.total > :total order by p.orderedOn desc",
            "findFirst3ByCustomerFullNameContainingIgnoreCaseOrPriorityIsNull", "select p from PurchaseOrder p left join p.customer customer where upper(customer.fullName) like upper(%:name%) or p.priority is null",
            "findByCustomerIdIn", "select p from PurchaseOrder p where p.customer.id in :customers",
            "findDistinctByProductsLabelStartingWith", "select distinct p from PurchaseOrder p left join p.products products where products.label like :start%",
            "existsByOrderedOnBetween", "select p.id from PurchaseOrder p where p.orderedOn between :from and :to",
            "countByProductsIsEmpty", "select count(p) from PurchaseOrder p where p.products is empty",
            "deleteByCustomer (lecture avant suppression)", "select p from PurchaseOrder p where p.customer = :customer");
        Map<String, String> found = new HashMap<>();
        for (var q : p.queries()) found.put(q.get("label").toString().replace("OrderRepository.", ""), q.get("query").toString());
        expected.forEach((k, v) -> assertEquals(v, found.get(k), k));
        for (var q : p.queries()) if (q.get("label").toString().contains("findFirst3")) assertEquals(3, q.get("limit"));
        // Hibernate accepts each of them, with and without values.
        for (String q : expected.values()) assertFalse(sql(p, new Project.Request(q)).isBlank(), q);
        contains(sql(p, new Project.Request(expected.get("findFirst3ByCustomerFullNameContainingIgnoreCaseOrPriorityIsNull"), null, Map.of("name", "bob"), Map.of(), null, null, null)), "'%bob%'");
    }

    @Test void otherDatabases() throws Exception {
        try (Project p = Project.load(new Project.Options(Path.of("src/test/fixtures/hibernate6-spring"), "mysql", null, false, Map.of()), s -> {})) {
            contains(sql(p, new Project.Request("select c from Customer c where c.fullName = :n", null, Map.of("n", "a\\b"), Map.of(), null, 3, null)), "'a\\\\b' limit 3");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"hibernate5-gradle", "hibernate6-spring"})
    void foldersWithSpacesAndAccents(String name, @org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
        Path source = Path.of("src/test/fixtures", name), copy = temp.resolve("mon été " + name);
        try (var files = Files.walk(source)) {
            for (Path f : (Iterable<Path>) files.filter(x -> !x.toString().matches(".*[\\\\/](target|build|\\.gradle)([\\\\/].*)?"))::iterator) Files.copy(f, copy.resolve(source.relativize(f)));
        }
        try (Project p = Project.load(new Project.Options(copy, null, null, true, Map.of()), s -> {})) { assertEquals(6, p.entities().size()); }
    }

    @Test void formatKeepsStringsAndBetween() {
        assertEquals("select a\nfrom t\nwhere a between 1 and 2\n  and b=' from x '", Format.sql("select a from t where a between 1 and 2 and b=' from x '"));
    }
}
