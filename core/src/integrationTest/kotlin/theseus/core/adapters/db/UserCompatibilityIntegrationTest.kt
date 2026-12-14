package theseus.core.adapters.db

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import theseus.core.application.AccountsService
import theseus.core.application.UserService
import theseus.core.config.DatabaseConfig
import theseus.core.domain.DomainException
import theseus.core.domain.user.AccountException
import theseus.core.domain.user.Gender
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Будущие значения и колонка существуют только в одноразовой тестовой БД. */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserCompatibilityIntegrationTest {
    private val postgres = PostgreSQLContainer("postgres:17-alpine")
    private lateinit var db: CoreDatabase
    private lateinit var repository: ExposedUserRepository
    private val now = Instant.parse("2026-12-12T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @BeforeAll fun start() {
        postgres.start()
        db = CoreDatabase.connect(DatabaseConfig(postgres.jdbcUrl, postgres.username, postgres.password, 5))
        db.migrate()
        repository = ExposedUserRepository(db)
        sql("alter table users add column future_note text")
        for (field in listOf("role", "status", "gender")) {
            sql("alter table users drop constraint users_${field}_check")
        }
        sql("alter table invites drop constraint invites_gender_check")
    }

    @AfterAll fun stop() {
        db.close()
        postgres.stop()
    }

    @Test fun `future user values do not break lists grant access or get overwritten`() =
        runTest {
            val service = AccountsService(repository, clock)
            val known = repository.createUser(100, Gender.UNSPECIFIED, now)
            for ((index, field) in listOf("role", "status", "gender").withIndex()) {
                val created = repository.createUser(200L + index, Gender.UNSPECIFIED, now)
                service.update(created.id, "Проверка", "UTC", null)
                sql("update users set $field='FUTURE_VALUE', future_note='preserved' where id=${created.id}")
                if (field == "status") sql("update users set revoked_at='2026-12-11T00:00:00Z' where id=${created.id}")
                val unsupported = requireNotNull(repository.findById(created.id))
                assertEquals(
                    "unsupported_state",
                    assertThrows<DomainException> { UserService(repository).requireActive(created.id) }.error.code,
                )
                assertEquals("unsupported_state", assertThrows<AccountException> { service.update(created.id, "Нельзя", null, null) }.code)
                assertEquals("unsupported_state", assertThrows<AccountException> { service.access(created.id, false) }.code)
                assertNotNull(service.users().firstOrNull { it.user.id == known.id })
                repository.saveUser(unsupported.copy(name = "Имя изменено репозиторием"), now.plusSeconds(1))
                assertEquals("FUTURE_VALUE:preserved", value("select $field || ':' || future_note from users where id=${created.id}"))
                if (field ==
                    "status"
                ) {
                    assertEquals(
                        "preserved",
                        value(
                            "select case when revoked_at='2026-12-11T00:00:00Z' then 'preserved' else 'changed' end from users where id=${created.id}",
                        ),
                    )
                }
            }
        }

    @Test fun `future invitation remains readable and cannot create user or be revoked`() =
        runTest {
            val service = AccountsService(repository, clock, newCode = { "future-invite-code" })
            val (invite, code) = service.createInvite(Gender.FEMALE, null)
            sql("update invites set gender='FUTURE_GENDER' where id=${invite.id}")
            assertNotNull(service.invites("all").firstOrNull { it.id == invite.id })
            assertEquals("unsupported_state", assertThrows<AccountException> { service.activate(998, code) }.code)
            assertEquals("unsupported_state", assertThrows<AccountException> { service.revokeInvite(invite.id) }.code)
            assertEquals(null, repository.findByChatId(998))
            assertEquals("FUTURE_GENDER", value("select gender from invites where id=${invite.id}"))
        }

    @Test fun `unknown existing administrator does not break startup or overwrite stored role`() =
        runTest {
            val profile =
                theseus.core.domain.user
                    .AdminProfile(999, "", Gender.UNSPECIFIED, java.time.ZoneId.of("UTC"))
            val admin = repository.ensureAdmin(profile, now)
            sql("update users set role='FUTURE_ADMIN' where id=${admin.id}")
            val loaded = repository.ensureAdmin(profile, now.plusSeconds(1))
            assertEquals(false, loaded.isSupported)
            assertEquals("FUTURE_ADMIN", value("select role from users where id=${admin.id}"))
        }

    @Test fun `old migration reader accepts a future additive migration without removing its data`() =
        runTest {
            val known = repository.createUser(1001, Gender.UNSPECIFIED, now)
            sql("update users set future_note='future migration data' where id=${known.id}")
            sql(
                """insert into flyway_schema_history(installed_rank,version,description,type,script,checksum,installed_by,execution_time,success)
                select max(installed_rank)+1,'999','future additive fixture','SQL','V999__future_fixture.sql',1,current_user,1,true
                from flyway_schema_history""",
            )
            try {
                db.migrate()
                assertEquals(true, db.isHealthy())
                assertNotNull(repository.findById(known.id))
                assertEquals("future migration data", value("select future_note from users where id=${known.id}"))
                assertEquals("999", value("select version from flyway_schema_history where version='999'"))
            } finally {
                sql("delete from flyway_schema_history where version='999'")
            }
        }

    @Test fun `checksum mismatch still fails migration validation`() {
        val original = value("select checksum from flyway_schema_history where version='1'").toInt()
        sql("update flyway_schema_history set checksum=0 where version='1'")
        try {
            val failure = assertThrows<RuntimeException> { db.migrate() }
            assertEquals("FlywayValidateException", failure.javaClass.simpleName)
        } finally {
            sql("update flyway_schema_history set checksum=$original where version='1'")
        }
    }

    @Test fun `invalid timezone is not hidden as an unsupported enum`() =
        runTest {
            val created = repository.createUser(1002, Gender.UNSPECIFIED, now)
            sql("update users set timezone='Broken/Zone' where id=${created.id}")
            try {
                assertThrows<java.time.zone.ZoneRulesException> { repository.findById(created.id) }
            } finally {
                sql("update users set timezone=null where id=${created.id}")
            }
        }

    private fun sql(statement: String) {
        db.dataSource().connection.use { connection -> connection.createStatement().use { it.execute(statement) } }
    }

    private fun value(query: String): String =
        db.dataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { row ->
                    check(row.next())
                    row.getString(1)
                }
            }
        }
}
