package theseus.core.domain.user

import java.time.Instant
import java.time.ZoneId

enum class UserRole { USER, ADMIN, UNSUPPORTED }

enum class UserStatus { ONBOARDING, ACTIVE, REVOKED, UNSUPPORTED }

/** Грамматический род пользователя: задаётся админом, по имени не угадывается. */
enum class Gender { MALE, FEMALE, UNSPECIFIED, UNSUPPORTED }

data class User(
    val id: Long,
    val chatId: Long,
    val role: UserRole,
    val status: UserStatus,
    val name: String?,
    val gender: Gender,
    val timezone: ZoneId?,
    val createdAt: Instant,
    val onboardedAt: Instant?,
    /** Исходные неизвестные значения нужны для записи других полей без потери данных. */
    val rawRole: String? = null,
    val rawStatus: String? = null,
    val rawGender: String? = null,
) {
    val roleValue: String get() = rawRole ?: role.name
    val statusValue: String get() = rawStatus ?: status.name
    val genderValue: String get() = rawGender ?: gender.name

    /** Неподдерживаемый профиль читается, но не разрешает доступ или изменение. */
    val isSupported: Boolean get() =
        role != UserRole.UNSUPPORTED &&
            status != UserStatus.UNSUPPORTED &&
            gender != Gender.UNSUPPORTED &&
            rawRole == null &&
            rawStatus == null &&
            rawGender == null
}

/** Профиль админа из конфига: создаётся при старте core. */
data class AdminProfile(
    val chatId: Long,
    val name: String,
    val gender: Gender,
    val timezone: ZoneId,
)
