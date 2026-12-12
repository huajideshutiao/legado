package io.legado.app.data

import androidx.room3.DeleteColumn
import androidx.room3.migration.AutoMigrationSpec

@DeleteColumn(tableName = "books", columnName = "order")
class Migration89To90 : AutoMigrationSpec
