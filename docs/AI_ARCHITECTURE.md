# JARVIS — stratégie du cerveau IA

## Décision

JARVIS adopte une architecture hybride et interchangeable :

- **Local** : un moteur installé dans l'application, sans envoi des conversations vers un serveur.
- **Connecté** : un fournisseur distant pourra être ajouté pour les tâches qui nécessitent davantage de capacité ou des informations en ligne.
- **Orchestrateur** : choisit le moteur selon le mode choisi par l'utilisateur et la disponibilité. Il ne transmet jamais silencieusement une conversation locale vers un service distant.

Aucune clé API ne doit être placée dans l'application ou dans Git. Un fournisseur distant nécessitera une configuration sécurisée et une information claire à l'utilisateur.

## Première piste locale à tester

- Runtime envisagé : llama.cpp avec intégration Android/JNI.
- Modèle candidat : Qwen3-1.7B au format GGUF, quantification Q4_K_M.
- Taille du fichier candidat : environ 1,28 Go.

Ce modèle est un candidat de test, pas un choix définitif. Le téléphone cible (Huawei Y9 2019, Kirin 710, 8 Go RAM) doit être mesuré en conditions réelles : temps de chargement, vitesse de génération, mémoire utilisée, chauffe et autonomie. Le modèle ne sera pas intégré au dépôt Git ; il sera téléchargé séparément par l'application après consentement.

## Règles de confidentialité

1. Mode local : aucun prompt envoyé sur Internet.
2. Mode connecté : avertir l'utilisateur que le texte est transmis au fournisseur choisi.
3. Ne jamais envoyer l'historique complet par défaut.
4. Ne pas conserver durablement les conversations sans autorisation.
5. Les outils du téléphone restent séparés du modèle : une réponse IA ne déclenche jamais seule une action sensible.

## Étapes de validation

1. Compiler le squelette Android.
2. Ajouter l'interface abstraite du moteur IA.
3. Intégrer le runtime local et mesurer le modèle candidat sur le téléphone.
4. Ajouter un fournisseur connecté facultatif, après définition de la sécurité et du budget.
5. Construire l'orchestrateur avec choix explicite du mode.

## Références techniques

- Qwen3-1.7B GGUF : https://huggingface.co/Qwen/Qwen3-1.7B-GGUF
- Documentation llama.cpp : https://github.com/ggml-org/llama.cpp
