# kotlinx.serialization : conserver les serializers générés
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * { @kotlinx.serialization.Serializable <methods>; }

# kotlinx.serialization : serializers générés, Companion et serializer(...)
# retrouvés par réflexion (`serializer<T>()`, polymorphisme) pour les classes
# du projet.
-keep,includedescriptorclasses class fr.moovie.tv.**$$serializer { *; }
-keepclassmembers class fr.moovie.tv.** {
    *** Companion;
}
-keepclasseswithmembers class fr.moovie.tv.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ViewModels instanciés par réflexion par la fabrique de lifecycle :
# UpdateViewModel(Application) via AndroidViewModelFactory, les autres via
# leur constructeur sans argument.
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    <init>(android.app.Application);
}
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>();
}

# Enums persistés ou échangés par nom (valueOf / name) : on garde leurs noms
# par prudence, un renommage casserait les réglages et sauvegardes existants.
-keepclassmembers enum fr.moovie.tv.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# OkHttp : fournisseurs TLS optionnels absents d'Android.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
