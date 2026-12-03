# Première interaction vocale JARVIS (mode bouton)

## Pourquoi cette méthode
Le test KWS de démonstration contient des mots-clés de modèle qui ne sont pas éditables depuis l'interface. On ne demande plus à l'utilisateur de configurer cette application externe.

## Étape actuelle
La première interaction est un test vocal déclenché volontairement par un bouton dans l'application JARVIS :
1. L'utilisateur appuie sur « PARLER À JARVIS ».
2. Android demande l'autorisation du microphone.
3. Le service de reconnaissance vocale configuré sur le téléphone essaie de transcrire une phrase en français.
4. JARVIS affiche la phrase reconnue et la répète avec la synthèse vocale.

## Limites et confidentialité
- Ce mode n'est pas un détecteur « Hey JARVIS » permanent.
- La reconnaissance Android peut dépendre du service vocal installé et d'une connexion Internet. Ne pas promettre un fonctionnement hors ligne.
- Le microphone n'est activé qu'après l'appui sur le bouton et l'autorisation explicite.
- Aucun enregistrement audio n'est conservé par le code de cette première étape.
- L'application ne déclenche aucune action du téléphone à partir de la phrase reconnue.

## Après le test
Quand le bouton fonctionne sur le Huawei Y9 2019 / Android 9.1, ajouter une vraie détection locale de mot-clé « Hey JARVIS », puis un service visible compatible avec les règles Android et les restrictions EMUI. La détection permanente reste à valider séparément.
