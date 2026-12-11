# WebEtu Resto

Application Android native légère (Kotlin + Material 3) pour l'automatisation des réservations de repas universitaires (PROGRES / ONOU) en Algérie.

## Nouveautés de la v2.0.3

- **Résilience réseau & transport HTTP** : en-tête `Content-Length` explicite sur les requêtes `DELETE` d'annulation, gestion propre des réponses d'erreur vides (`401`/`403`/`502`), protection contre les pages HTML de maintenance (PROGRES/ONOU) et prise en charge complète de la pagination sur l'historique des réservations.
- **Récupération de session & sécurité** : détection élargie des jetons PROGRES expirés côté ONOU (`400`/`422`), propagation du contexte étudiant rafraîchi en récupération Tier-3, distinction claire code 2FA requis vs code incorrect/expiré, et auto-réparation du coffre Android Keystore en cas d'invalidation système.
- **Interface, mise à jour & OEM** : réinstallation directe de l'APK déjà téléchargé et vérifié après autorisation des sources inconnues, remplissage automatique du nom du restaurant après migration, protection contre les changements rapides de compte, nettoyage correct du mot de passe si « Se souvenir de moi » est décoché, et visibilité Android 11+ pour les paramètres de démarrage automatique constructeur.

## Nouveautés de la v2.0.2

- **Correctif d'authentification ONOU (HTTP 422)** : prise en charge des réponses PROGRES retournant l'identifiant de wilaya sous forme de chaîne JSON entre guillemets (`"25"`) et réparation automatique en arrière-plan des contextes étudiants enregistrés avec une wilaya nulle.

## Nouveautés de la v2.0.1

- **Interface fidèle à la v1.4.1** : suppression du sélecteur de compte en double sous l'en-tête, alignement 1-à-1 des cartes, interrupteurs et jours de la semaine, et déplacement de l'ascenseur au bord droit sans chevauchement.

## Nouveautés de la v2.0.0

- **Application 100 % native Kotlin** : remplacement complet du moteur Flutter afin de réduire la taille de l'APK à environ 3 à 5 Mo (APK universel unique compatible arm64, armv7 et x86_64), avec démarrage instantané et consommation mémoire minimale.
- **Multi-comptes sur le même appareil** : enregistrez et basculez entre plusieurs comptes étudiants (pratique pour aider un proche ou un ami sur iPhone). Chaque compte conserve son propre restaurant, ses repas, ses jours actifs et son état de réservation automatique.
- **Exécution séquentielle et isolée en arrière-plan** : Android WorkManager exécute automatiquement toutes les 4 heures chaque compte activé avec une session isolée, une vérification en 2 passes sur les serveurs ONOU et une reprise automatique après perte de réseau.
- **Mise à jour intégrée avec vérification SHA-256** : vérification directe sur GitHub Releases, téléchargement de l'APK directement dans l'application avec barre de progression et contrôle d'empreinte SHA-256 avant installation.
- **Sécurité renforcée** :
  - Validation stricte des certificats HTTPS standard du système Android.
  - Chiffrement des mots de passe et jetons PROGRES / ONOU au repos via Android Keystore (AES-256-GCM).
- **Mise à niveau transparente depuis la v1.x** : conservation de l'identifiant d'application (`versionCode = 10000`), nettoyage automatique des anciennes tâches Flutter WorkManager et migration automatique des préférences et identifiants.

## Limite importante concernant la 2FA (Multi-comptes)

Si le compte d'un proche utilise la double authentification (2FA), le renouvellement silencieux du jeton ONOU reste actif tant que la session PROGRES est acceptée par le serveur. En cas d'expiration de la session PROGRES, une alerte ciblée s'affiche et votre proche devra vous transmettre son nouveau code 2FA à 6 chiffres pour reconnecter son compte.

## Note pour les builds personnels

Pour installer une mise à jour par-dessus les versions existantes sans désinstallation préalable, utilisez la même clé de signature Android (`~/.android/debug.keystore`) et pensez à sauvegarder ce fichier si vous changez de machine.

## Tests et compilation

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease
```
