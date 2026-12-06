# JARVIS Android

Assistant personnel Android, avec interface vocale et visuelle, contrôle explicite des actions sensibles et mémoire sous le contrôle de l'utilisateur.

## Principes du projet

- Application Android native en Kotlin.
- Architecture permettant d'utiliser un modèle local et, si l'utilisateur le choisit, des services nécessitant Internet.
- Aucune dépendance obligatoire à un service cloud pour les fonctions locales.
- Les actions importantes demandent une confirmation.
- Mémoire temporaire par défaut ; toute mémoire durable nécessite une autorisation explicite.
- Permissions Android demandées au moment où une fonction en a réellement besoin.
- Pas de secrets, clés privées ou modèles volumineux dans le dépôt.

## État actuel

- Application Android native en Kotlin, interface construite en code.
- **Reconnaissance vocale hors ligne** :
  - Vosk (modèle français téléchargé au premier lancement) pour la veille « Jarvis, une fois » et la dictée longue ;
  - Sherpa-ONNX comme moteur principal de conversation, Whisper.cpp uniquement en secours quand Sherpa n'a rien reconnu (modèles installables depuis les paramètres).
- **Cerveau local** : llama.cpp (JNI) avec un modèle GGUF importé par l'utilisateur, chargé à la première question (pas au démarrage).
- **Skills locaux** : contrôle du téléphone (ouvrir une application, volume, accueil, lecture/pause via le service d'accessibilité facultatif), notes, calculatrice, recherche web DuckDuckGo sur demande explicite.
- **Gemini** : clé personnelle stockée chiffrée (Android Keystore) ; sert aujourd'hui au test de connexion et à la remise au propre des devoirs dictés.
- **Supabase** : catalogue de compétences en lecture seule.

## Feuille de route

1. ✅ Stabilisation : crashs, micro unique, mémoire, code mort, signature stable.
2. Cerveau hybride : Gemini comme cerveau principal quand Internet est disponible, modèle local en secours hors connexion.
3. Simplifier la reconnaissance vocale (un seul modèle Vosk partagé entre l'écran et le service).
4. Découper `MainActivity` et `VoiceSessionService` (orchestrateur unique, machine à états).

## Environnement visé

- Android Gradle Plugin 8.7.3
- Kotlin 2.0.21
- JDK 17
- Android SDK 35
- Minimum Android 8.0 (API 26)

## Signature des APK

Voir [docs/SIGNATURE_APK.md](docs/SIGNATURE_APK.md) pour que les mises à jour s'installent sans désinstaller l'application.
