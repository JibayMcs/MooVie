package fr.moovie.tv

import android.app.Application
import android.content.Context
import android.os.Build
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import fr.moovie.tv.data.net.moovieImageLoaderBuilder
import fr.moovie.tv.data.net.AppDns
import fr.moovie.tv.data.net.Connectivity
import fr.moovie.tv.data.settings.LocaleManager
import fr.moovie.tv.data.settings.SettingsRepository
import fr.moovie.tv.data.store.appContext
import fr.moovie.tv.exit.AppExit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Point d'entrée applicatif. Applique la préférence DoH au client d'extraction
 * dès le démarrage puis à chaque changement dans les réglages (le résolveur est
 * mutable et thread-safe).
 */
class MooVieApp : Application(), SingletonImageLoader.Factory {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Applique la langue choisie au contexte de l'Application : sinon les chaînes
    // résolues côté ViewModel (getApplication().getString(), ex. titres de rangées)
    // resteraient dans la locale système même après un changement de langue.
    override fun attachBaseContext(base: Context) {
        // Contexte pour les repos jvmCommon (chemin des fichiers DataStore) :
        // posé ici, avant toute création de ViewModel.
        appContext = base
        super.attachBaseContext(LocaleManager.wrap(base))
    }

    // Chargeur unique : écrans, splash et notification passent par lui.
    // ARGB_8888 conservé : Coil 3.0.4 n'a plus d'allowRgb565 (seul bitmapConfig
    // existe, valable pour toute image) et RGB_565 casserait les logos transparents.
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        moovieImageLoaderBuilder(context)
            .components {
                // WebP animé du splash : ImageDecoder n'existe qu'à partir d'Android 9.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) add(AnimatedImageDecoder.Factory())
            }
            .build()

    override fun onCreate() {
        super.onCreate()
        // Sonde réseau : posée au démarrage du processus, pas d'un écran. Le
        // premier relevé décide de ce que l'accueil affiche, et un service de
        // fond — la synchro, la file de téléchargement — a besoin de la réponse
        // même si aucune Activity n'est vivante.
        Connectivity.start()
        // Le passage en arrière-plan se juge pour l'application entière, pas
        // pour une Activity : seul le processus voit toutes les siennes. Voir
        // AppExit, sur téléviseur, quitter ferme réellement.
        AppExit.install(this)
        val settings = SettingsRepository()
        scope.launch {
            combine(settings.dohEnabled, settings.dohProvider) { enabled, provider ->
                enabled to provider
            }.collect { (enabled, provider) ->
                AppDns.configure(enabled, provider)
            }
        }
    }
}
