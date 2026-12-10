'use strict';

// Point d'entrée de la suite. `node --test tools/dashboard/` n'exécute que le
// fichier `main` de package.json : ce fichier charge donc chaque suite, qui
// enregistre ses tests auprès de node:test à son chargement.

require('./diagnose.test.js');
require('./config.test.js');
require('./lanceur.test.js');
require('./mcp.test.js');
require('./cfaccess.test.js');
require('./sondes.test.js');
