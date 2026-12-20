<div align="center">

<img src="docs/icon.png" alt="" width="96">

# HQL SQL Converter

**Convertis tes requêtes HQL en SQL, et SQL en HQL, avec les vraies entités de ton projet Hibernate, sans base de données et sans démarrer ton application.**

[Installation](#installation) · [Utilisation](#utilisation) · [Ligne de commande](#ligne-de-commande) · [Limites](#limites)

[![build](https://github.com/mazy06/hql-sql-converter/actions/workflows/build.yml/badge.svg)](https://github.com/mazy06/hql-sql-converter/actions/workflows/build.yml)
[![version](https://img.shields.io/github/v/release/mazy06/hql-sql-converter?label=version)](https://github.com/mazy06/hql-sql-converter/releases/latest)
![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)
![Hibernate 5 · 6 · 7](https://img.shields.io/badge/Hibernate-5%20%C2%B7%206%20%C2%B7%207-59666C)
![macOS · Windows](https://img.shields.io/badge/macOS%20%C2%B7%20Windows-lightgrey)
[![Licence MIT](https://img.shields.io/badge/licence-MIT-lightgrey)](LICENSE)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/hql-vers-sql-sombre.png">
  <img src="docs/hql-vers-sql-clair.png" alt="Conversion d'une requête HQL en SQL avec ses paramètres" width="850">
</picture>

[Application de bureau](https://github.com/mazy06/hql-sql-converter/releases/tag/desktop-1.0.0) · [Code signing policy](CODE_SIGNING.md)

</div>

## Pourquoi

Tu débogues une requête HQL et tu veux la lancer dans `psql` ou DBeaver. Les logs d'Hibernate donnent du SQL rempli de `?`, et il faut exécuter le code pour les obtenir. Dans l'autre sens, tu as mis au point une requête SQL et tu dois la réécrire à la main avec tes entités.

HQL SQL Converter charge ton projet et fait les deux conversions.

## Fonctionnalités

- **HQL → SQL exécutable** : les paramètres sont remplacés par leurs valeurs (enums, dates, UUID, listes `in`, convertisseurs JPA). Ceux que tu laisses vides restent visibles sous la forme `:nom`.
- **SQL → HQL vérifié** : jointures transformées en associations, tables de jointure, héritage, enums. Le résultat est recompilé par Hibernate, et le SQL régénéré est affiché pour comparaison.
- **Filtres Hibernate** : active un `@Filter` et vois la condition ajoutée au SQL.
- **Requêtes du projet** : les `@Query` de Spring Data et les `@NamedQuery` sont listées, un clic suffit pour les convertir.
- **Méthodes Spring Data** : `findByNameAndStatus` et les autres sont traduites en HQL, puis en SQL, par la version de Spring Data de ton projet.
- **Thème clair et thème sombre** : l'application suit ton système, et un bouton permet de changer.
- **Interface et ligne de commande**, avec une commande `check` qui teste toutes les requêtes du projet.

## Compatibilité

| | |
|---|---|
| Hibernate | 5, 6 et 7 (testé avec 5.6, 6.6 et 7.1) |
| Projets | Maven, Gradle, multi-modules, JAR ou WAR Spring Boot |
| Frameworks | Spring Boot ou Hibernate seul. Les réglages Quarkus et Micronaut sont lus, mais pas encore testés |
| Bases | PostgreSQL, MySQL, MariaDB, Oracle, SQL Server, H2 |

## Installation

Télécharge la [dernière version](https://github.com/mazy06/hql-sql-converter/releases/latest) :

| Système | Fichier |
|---|---|
| macOS, puce Apple | [HQL-SQL-Converter-macos.dmg](https://github.com/mazy06/hql-sql-converter/releases/latest/download/HQL-SQL-Converter-macos.dmg) |
| Windows | [HQL-SQL-Converter-windows.zip](https://github.com/mazy06/hql-sql-converter/releases/latest/download/HQL-SQL-Converter-windows.zip) |
| Tous, avec Java 17 ou plus | [hql-sql-converter.jar](https://github.com/mazy06/hql-sql-converter/releases/latest/download/hql-sql-converter.jar) |

Les deux premiers embarquent leur propre Java. Ils ne sont pas signés : macOS et Windows affichent un avertissement au premier lancement. Sur macOS, autorise l'application dans Réglages Système, Confidentialité et sécurité.

Le fichier JAR se lance ainsi :

```bash
java -jar hql-sql-converter.jar
```

## Utilisation

1. Choisis la racine de ton projet, ou son JAR, puis **Charger**.
2. Clique sur une requête de la liste, ou colle la tienne.
3. **Convertir** (`⌘ Entrée` ou `Ctrl+Entrée`), renseigne les paramètres, puis reconvertis.

La base visée et le JDK du projet se règlent avec le bouton de réglages, en haut à droite.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/sql-vers-hql-sombre.png">
  <img src="docs/sql-vers-hql-clair.png" alt="Conversion d'une requête SQL en HQL vérifiée par Hibernate" width="850">
</picture>

### Ligne de commande

```bash
java -jar hql-sql-converter.jar hql2sql --project ~/mon-projet \
  --param status=ACTIVE --param ids=1,2,3 \
  "select o from PurchaseOrder o join o.customer c where c.status = :status and o.id in :ids"
```

```sql
select po1_0.id,po1_0.customer_id,po1_0.ordered_on,po1_0.priority,po1_0.tenant_id,po1_0.total
from orders po1_0
join customer c1_0 on c1_0.id=po1_0.customer_id
where c1_0.status='ACTIVE'
  and po1_0.id in (1,2,3);
```

```bash
java -jar hql-sql-converter.jar sql2hql --project ~/mon-projet \
  "select p.label from orders o
   join order_product op on op.order_id = o.id
   join product p on p.id = op.product_id
   where o.customer_id = 7"
```

```sql
select p.label
from PurchaseOrder o
  join o.products p
where o.customer.id = 7
```

| Commande | Rôle |
|---|---|
| `hql2sql` | Convertit du HQL ou du JPQL en SQL |
| `sql2hql` | Convertit du SQL en HQL et le fait vérifier |
| `list` | Liste les requêtes trouvées dans le projet |
| `check` | Teste la conversion de toutes ces requêtes |

`--help` détaille les options : base visée, JDK, filtres, pagination, réglages Hibernate.

## Comment ça marche

```mermaid
flowchart LR
  A[Ton projet] -->|Maven, Gradle ou JAR| B[Classes et dépendances]
  B --> C[Processus séparé<br/>avec le Hibernate du projet]
  C -->|HQL| D[Faux pilote JDBC]
  D --> E[SQL et valeurs]
  C -->|mapping| F[Traducteur SQL]
  F -->|HQL proposé| C
```

Hibernate démarre dans un processus séparé avec **la version de ton projet**. Un faux pilote JDBC intercepte le SQL au moment où il partirait vers la base : c'est donc celui qu'Hibernate produit réellement. Aucune connexion n'est ouverte.

## Limites

- **« Vérifié » veut dire qu'Hibernate accepte le HQL**, pas que les deux requêtes sont équivalentes dans tous les cas. Compare le SQL régénéré avec l'original.
- Certains SQL n'ont pas d'équivalent HQL : opérateurs `jsonb`, fonctions dans `FROM`, `INSERT … ON CONFLICT`. L'outil le signale.
- Hibernate 5 ne connaît ni `LIMIT`, ni `WITH`, ni les sous-requêtes dans `FROM`.
- Pour une méthode Spring Data, le SQL est équivalent à celui de l'application, mais sa forme peut varier un peu. Les méthodes `deleteBy…` montrent la lecture que Spring Data fait avant de supprimer.
- Si ton projet utilise un Java plus récent que celui de l'application, indique son JDK.

> [!WARNING]
> Charger un projet exécute son build et du code de ses classes. Ne charge que des projets de confiance.

## Développement

```bash
mvn test
```

Pour construire les paquets, il faut un JDK 21 ou plus : `./packaging/package.sh` sur macOS, `.\packaging\package.ps1` sur Windows. Ils arrivent dans `dist`.

Les tests chargent trois vrais projets d'exemple (Hibernate 5 avec Gradle, 6 avec Spring Boot 3, 7 en multi-modules). Ils demandent Maven, Gradle et, la première fois, un accès réseau.

| Dossier | Contenu |
|---|---|
| `project/` | Analyse du build et dialogue avec le processus Hibernate |
| `worker/` | Démarrage d'Hibernate, faux JDBC, export du mapping |
| `sql/` | Traduction SQL → HQL |
| `ui/`, `cli/` | Interface et ligne de commande |

## Licence

[MIT](LICENSE)
