package com.fishlegal.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Local species library entry. Bundled at install time, expanded via
 * background sync when new species data is downloaded.
 */
@Entity(tableName = "species")
data class Species(
    @PrimaryKey val id: String,
    val commonName: String,
    val scientificName: String,
    val family: String,
    val imageAssetPath: String?,
    val description: String?,
    /** Index into the camera ML model's label list, or null if this species is in
     * the regulations library but the current on-device model can't recognize it
     * yet (e.g. it's only identifiable by manual lookup for now). */
    val modelLabelIndex: Int?
)
