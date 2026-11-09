# SYNTHETIC DBLP XML fixtures (hadoop-engineer)

Every file in this directory is SYNTHETIC. None of it is dblp data, and none of it is evidence
that native dblp XML has been parsed. The repository has no native dblp XML sample
(datasets/samples/SAMPLES.md); the real-data sample run uses the committed SPARQL JSON.

The files are ASCII only. Non-ASCII text is written as entity or character references. Raw
ISO-8859-1 and UTF-8 bytes are generated at test time from code points (see `Generated.scala`).

| file | purpose |
|---|---|
| `synthetic-entities.dtd` | pinned entity table: 4 character entities, 1 parameter entity (ignored), 1 commented-out entity (ignored) |
| `basic.xml` | 6 records of 5 selected types plus 1 `www` record (skipped): inline title markup, multiline title, entities, a non-BMP character reference, ORCID attribute, DOI and arXiv `ee` links, homonym suffix, missing year, malformed year, editors only |
| `defects.xml` | missing key, malformed key, missing title, blank author, undeclared entity, identical duplicate, conflicting duplicate, stray text between records, DOCTYPE inside a record, record without an end tag |
| `hostile-internal-subset.xml` | internal DTD subset declaring an external entity: the whole input is refused before any record is read |
