package fr.moovie.tv.data.store

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences

internal actual fun gestionnaireCorruption(
    produire: (CorruptionException) -> Preferences,
): ReplaceFileCorruptionHandler<Preferences> = ReplaceFileCorruptionHandler(produire)
