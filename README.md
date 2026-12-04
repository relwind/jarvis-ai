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

- Application Android native en Kotlin.
- Reconnaissance vocale française hors ligne avec Vosk (modèle téléchargé une seule fois au premier lancement).
- Dictée continue : les pauses de silence terminent un segment de reconnaissance, mais ne terminent pas la session.
- Fin de dictée par le bouton ou la commande vocale « JARVIS, j'ai terminé ».
- Le moteur conversationnel IA et le contrôle du téléphone ne sont pas encore intégrés.
- La dictée continue actuelle fonctionne tant que l'écran de l'application reste actif ; l'écoute en arrière-plan et le mot d'activation permanent seront traités séparément.

## Environnement visé

- Android Gradle Plugin 8.7.3
- Kotlin 2.0.21
- JDK 17
- Android SDK 35
- Minimum Android 8.0 (API 26)

## Prochaines étapes

1. Vérifier que le projet compile sur Android.
2. Ajouter une interface de conversation simple.
3. Évaluer un moteur IA local compatible avec l'appareil cible.
4. Ajouter la voix, la mémoire contrôlée et les outils Android progressivement.
