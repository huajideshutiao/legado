package io.legado.app.help.sync

sealed interface SyncDataTarget {
    val key: String
    val categories: List<SyncCategory>

    data class Group(val group: SyncGroup) : SyncDataTarget {
        override val key: String get() = group.key
        override val categories: List<SyncCategory>
            get() = group.categories.filter { it != SyncCategory.SOURCE_LOGIN }
    }

    data class Category(val category: SyncCategory) : SyncDataTarget {
        override val key: String get() = category.key
        override val categories: List<SyncCategory> get() = listOf(category)
    }
}

val syncDataTargets: List<SyncDataTarget> = listOf(
    SyncDataTarget.Group(SyncGroup.READING),
    SyncDataTarget.Category(SyncCategory.BOOK_SOURCE),
    SyncDataTarget.Category(SyncCategory.SOURCE_LOGIN),
    SyncDataTarget.Group(SyncGroup.RULES),
    SyncDataTarget.Group(SyncGroup.CONFIG),
)
