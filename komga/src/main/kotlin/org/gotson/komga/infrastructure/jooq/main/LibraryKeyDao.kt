package org.gotson.komga.infrastructure.jooq.main

import org.gotson.komga.domain.model.ProtectedLibraryKey
import org.gotson.komga.domain.persistence.LibraryKeyRepository
import org.gotson.komga.infrastructure.jooq.SplitDslDaoBase
import org.gotson.komga.jooq.main.Tables
import org.gotson.komga.jooq.main.tables.records.LibraryKeyRecord
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import java.time.LocalDateTime
import java.time.ZoneId

@Component
class LibraryKeyDao(
  dslRW: DSLContext,
  @Qualifier("dslContextRO") dslRO: DSLContext,
) : SplitDslDaoBase(dslRW, dslRO),
  LibraryKeyRepository {
  private val k = Tables.LIBRARY_KEY

  override fun findByIdOrNull(keyId: String): ProtectedLibraryKey? =
    dslRO
      .selectFrom(k)
      .where(k.ID.eq(keyId))
      .fetchOne()
      ?.toDomain()

  override fun findLastByLibraryIdOrNull(libraryId: String): ProtectedLibraryKey? =
    dslRO
      .selectFrom(k)
      .where(k.LIBRARY_ID.eq(libraryId))
      .orderBy(k.CREATED_DATE.desc())
      .limit(1)
      .fetchOne()
      ?.toDomain()

  override fun findAll(): Collection<ProtectedLibraryKey> = dslRO.selectFrom(k).fetch { it.toDomain() }

  override fun save(key: ProtectedLibraryKey) {
    val now = LocalDateTime.now(ZoneId.of("Z"))
    dslRW
      .insertInto(k, k.ID, k.LIBRARY_ID, k.CONTENT, k.CREATED_DATE, k.LAST_MODIFIED_DATE)
      .values(key.id, key.libraryId, key.content, now, now)
      .onDuplicateKeyUpdate()
      .set(k.LIBRARY_ID, key.libraryId)
      .set(k.CONTENT, key.content)
      .set(k.LAST_MODIFIED_DATE, now)
      .execute()
  }

  private fun LibraryKeyRecord.toDomain() = ProtectedLibraryKey(id = id, libraryId = libraryId, content = content)
}
