// ----- Codici ANSI per colorare il terminale -----
private static final String RESET = "\033[0m";
private static final String BOLD = "\033[1m";
private static final String RED = "\033[31m";
private static final String GREEN = "\033[32m";
private static final String YELLOW = "\033[33m";
private static final String BLUE = "\033[34m";
private static final String CYAN = "\033[36m";

// ----- Set di caratteri disponibili -----
private static final String LOWERCASE = "abcdefghijklmnopqrstuvwxyz";
private static final String UPPERCASE = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
private static final String DIGITS = "0123456789";
private static final String SYMBOLS = "!@#$%^&*()-_=+[]{};:,.<>?/|~";

// ----- Parametri di esecuzione -----
private static char[] caratteri;
private static int lunghezza;
private static long spazioRicerca;
private static int numThread;
private static char[] passwordChars;

// Ogni quanti tentativi un thread scrive il suo contatore locale su quello atomico
private static final long FLUSH_INTERVAL = 100_000L;

// ----- Stato condiviso tra thread -----
private static final AtomicBoolean trovata = new AtomicBoolean(false);
private static AtomicLong[] tentativiPerThread;
private static AtomicReferenceArray<String> ultimoTentativoPerThread;
private static volatile String passwordTrovata = "";
private static volatile int threadVincitore = -1;
private static volatile long tempoInizioNs;
private static volatile int righeStampate = 0;

void main(String[] args) throws InterruptedException {
    stampaBanner();

    try (Scanner sc = new Scanner(System.in)) {
        caratteri = selezionaCaratteri(sc);

        IO.print(BOLD + CYAN + "[?] Inserisci la password da trovare: " + RESET);
        String password = sc.nextLine();
        lunghezza = password.length();

        if (lunghezza == 0) {
            IO.println(RED + "[!] Errore: la password non può essere vuota." + RESET);
            return;
        }
        if (!verificaSet(password)) {
            return;
        }

        passwordChars = password.toCharArray();

        try {
            spazioRicerca = calcolaSpazioRicerca(caratteri.length, lunghezza);
        } catch (ArithmeticException e) {
            IO.println(RED + "[!] Errore: lo spazio di ricerca supera il limite di un long (64 bit)." + RESET);
            return;
        }

        // Numero di thread = numero di core CPU (o forzato via riga di comando)
        int defaultThreads = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (args.length > 0) {
            try {
                numThread = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                numThread = defaultThreads;
            }
            if (numThread < 1) {
                IO.println(YELLOW + "[i] Numero thread non valido, uso " + defaultThreads + "." + RESET);
                numThread = defaultThreads;
            }
        } else {
            numThread = defaultThreads;
        }
        if (spazioRicerca < numThread) {
            numThread = (int) spazioRicerca;
        }

        tentativiPerThread = new AtomicLong[numThread];
        ultimoTentativoPerThread = new AtomicReferenceArray<>(numThread);
        for (int i = 0; i < numThread; i++) {
            tentativiPerThread[i] = new AtomicLong(0);
            ultimoTentativoPerThread.set(i, "...");
        }

        IO.println();
        IO.println(BLUE + "[i] Lunghezza rilevata:    " + RESET + lunghezza + " caratteri");
        IO.println(BLUE + "[i] Set di caratteri:      " + RESET + caratteri.length + " simboli");
        IO.println(BLUE + "[i] Spazio di ricerca:     " + RESET + String.format("%,d", spazioRicerca) + " combinazioni");
        IO.println(BLUE + "[i] Thread paralleli:      " + RESET + numThread);
        IO.println(BLUE + "[i] Ottimizzazioni:        " + RESET + "range contigui + incremento +1 + no String alloc");
        IO.println(YELLOW + "\n[*] Avvio attacco brute force ottimizzato...\n" + RESET);

        tempoInizioNs = System.nanoTime();

        // Suddivisione in range contigui equi: ogni thread decodifica solo la prima
        // combinazione del proprio blocco e poi avanza con incremento +1.
        Thread[] threads = new Thread[numThread];
        long chunkBase = spazioRicerca / numThread;
        long resto = spazioRicerca % numThread;
        long inizio = 0;

        for (int i = 0; i < numThread; i++) {
            long dimensione = chunkBase + (i < resto ? 1 : 0);
            final int idThread = i;
            final long start = inizio;
            final long count = dimensione;
            threads[i] = new Thread(() -> cerca(idThread, start, count), "Thread-" + i);
            inizio += dimensione;
        }

        long tempoTotaleNs;
        boolean watcherFermato;
        try (ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "WATCHER");
            t.setDaemon(true);
            return t;
        })) {
            for (Thread t : threads) t.start();
            watcher.scheduleAtFixedRate(() -> {
                if (!trovata.get()) {
                    stampaProgresso();
                }
            }, 0, 100, TimeUnit.MILLISECONDS);

            for (Thread t : threads) t.join();
            tempoTotaleNs = System.nanoTime() - tempoInizioNs;

            // Ferma e attende il watcher prima di pulire e stampare il risultato finale
            watcher.shutdownNow();
            watcherFermato = watcher.awaitTermination(1, TimeUnit.SECONDS);
        }

        if (righeStampate > 0) {
            IO.print("\033[F\033[K".repeat(righeStampate));
        }
        if (!watcherFermato) {
            IO.println(YELLOW + "[i] Avviso: il thread watcher ha impiegato più di 1 secondo a fermarsi." + RESET);
        }

        if (trovata.get()) {
            stampaSuccesso(passwordTrovata, tempoTotaleNs);
        } else {
            IO.println(RED + "[!] Password non trovata." + RESET);
        }
    }
}

/**
 * Calcola base^esponente verificando eventuali overflow a 64 bit.
 */
private static long calcolaSpazioRicerca(int base, int esponente) {
    long risultato = 1;
    for (int i = 0; i < esponente; i++) {
        risultato = Math.multiplyExact(risultato, base);
    }
    return risultato;
}

/**
 * Cuore dell'algoritmo: versione iterativa su range contigui.
 * <p>
 * Ogni combinazione è rappresentata come numero in base k (k = caratteri.length).
 * Esempio con k=26: aaaaa=0, aaaab=1, ..., zzzzz=11.881.375.
 * <p>
 * Ogni thread decodifica {@code start} una sola volta prima del ciclo, poi verifica
 * {@code count} combinazioni consecutive incrementando l'array di indici di +1,
 * eliminando divisioni e moduli dal loop critico.
 * <p>
 * Ottimizzazioni applicate:
 * 1) Nessuna allocazione di String dentro al loop
 * 2) Contatore locale flushato su atomico ogni FLUSH_INTERVAL
 * 3) Confronto char[] vs char[] con uscita anticipata al primo mismatch
 * 4) Incremento posizionale +1 senza operazioni % e /
 *
 * @param idThread identificativo del thread (per le statistiche)
 * @param start    indice della prima combinazione assegnata
 * @param count    numero di combinazioni da verificare
 */
private static void cerca(int idThread, long start, long count) {
    if (count <= 0) return;

    final char[] chars = caratteri;
    final int k = chars.length;
    final int len = lunghezza;
    final char[] pwd = passwordChars;

    char[] comb = new char[len];
    int[] indici = new int[len];

    // Decodifica iniziale eseguita una sola volta per thread
    long n = start;
    for (int i = len - 1; i >= 0; i--) {
        indici[i] = (int) (n % k);
        comb[i] = chars[indici[i]];
        n /= k;
    }

    long contLocale = 0;

    for (long passo = 0; passo < count; passo++) {
        // Controllo periodico del flag di terminazione (ogni 4096 tentativi)
        if ((contLocale & 4095) == 0 && trovata.get()) {
            tentativiPerThread[idThread].addAndGet(contLocale);
            return;
        }

        contLocale++;

        // Confronto carattere per carattere con uscita anticipata
        boolean match = true;
        for (int p = 0; p < len; p++) {
            if (comb[p] != pwd[p]) {
                match = false;
                break;
            }
        }
        if (match) {
            String trovataStr = new String(comb);
            if (trovata.compareAndSet(false, true)) {
                passwordTrovata = trovataStr;
                threadVincitore = idThread;
            }
            ultimoTentativoPerThread.set(idThread, trovataStr);
            tentativiPerThread[idThread].addAndGet(contLocale);
            return;
        }

        // Flush periodico del contatore locale
        if (contLocale >= FLUSH_INTERVAL) {
            tentativiPerThread[idThread].addAndGet(contLocale);
            contLocale = 0;
            ultimoTentativoPerThread.set(idThread, new String(comb));
        }

        // Avanzamento +1 in base k (propaga il riporto solo quando necessario)
        for (int i = len - 1; i >= 0; i--) {
            int next = indici[i] + 1;
            if (next < k) {
                indici[i] = next;
                comb[i] = chars[next];
                break;
            }
            indici[i] = 0;
            comb[i] = chars[0];
        }
    }

    // Flush finale del contatore locale
    tentativiPerThread[idThread].addAndGet(contLocale);
}

/** Banner ASCII iniziale */
private static void stampaBanner() {
    IO.println(CYAN + BOLD);
    IO.println("+========================================================+");
    IO.println("|     BRUTE FORCE PASSWORD CRACKER                       |");
    IO.println("+========================================================+");
    IO.println(RESET);
}

/** Menu di scelta del set di caratteri */
private static char[] selezionaCaratteri(Scanner sc) {
    IO.println(BOLD + "[?] Scegli il set di caratteri:" + RESET);
    IO.println("    " + GREEN + "1)" + RESET + " Solo numeri (0-9)                     [10 caratteri]");
    IO.println("    " + GREEN + "2)" + RESET + " Lettere minuscole (a-z)               [26 caratteri]");
    IO.println("    " + GREEN + "3)" + RESET + " Lettere minuscole + maiuscole         [52 caratteri]");
    IO.println("    " + GREEN + "4)" + RESET + " Lettere + numeri                      [62 caratteri]");
    IO.println("    " + GREEN + "5)" + RESET + " Tutto (lettere + numeri + simboli)    [90 caratteri]");
    IO.print(BOLD + "[>] Scelta: " + RESET);

    int scelta;
    try {
        scelta = Integer.parseInt(sc.nextLine().trim());
    } catch (NumberFormatException e) {
        scelta = 2;
    }
    if (scelta < 1 || scelta > 5) {
        IO.println(YELLOW + "[i] Scelta non valida, uso il set predefinito (a-z)." + RESET);
        scelta = 2;
    }

    String set = switch (scelta) {
        case 1 -> DIGITS;
        case 3 -> LOWERCASE + UPPERCASE;
        case 4 -> LOWERCASE + UPPERCASE + DIGITS;
        case 5 -> LOWERCASE + UPPERCASE + DIGITS + SYMBOLS;
        default -> LOWERCASE;
    };
    return set.toCharArray();
}

/** Verifica che ogni carattere appartenga al set */
private static boolean verificaSet(String password) {
    for (char c : password.toCharArray()) {
        boolean ok = false;
        for (char k : caratteri) {
            if (k == c) {
                ok = true;
                break;
            }
        }
        if (!ok) {
            IO.println(RED + "[!] Errore: il carattere '" + c +
                    "' non appartiene al set scelto." + RESET);
            return false;
        }
    }
    return true;
}

/** Somma i tentativi di tutti i thread */
private static long tentativiTotali() {
    long tot = 0;
    for (AtomicLong al : tentativiPerThread) tot += al.get();
    return tot;
}

/**
 * Dashboard live: stampa una riga per ogni thread più intestazione e totali.
 * Usa il codice ANSI "\033[F" per risalire e ridisegnare il blocco.
 */
private static void stampaProgresso() {
    double tempoSec = Math.max(1e-6, (System.nanoTime() - tempoInizioNs) / 1_000_000_000.0);

    long totale = tentativiTotali();
    long velocita = Math.round(totale / tempoSec);
    double progressoPerc = Math.min(100.0, (totale * 100.0) / spazioRicerca);
    long etaSec = velocita > 0 ? Math.max(0, (spazioRicerca - totale) / velocita) : 0;

    int barLength = 20;
    int filled = Math.min(barLength, (int) (progressoPerc / 100.0 * barLength));
    StringBuilder bar = new StringBuilder("[")
            .repeat("#", filled)
            .repeat("-", barLength - filled)
            .append("]");

    StringBuilder sb = new StringBuilder();
    sb.repeat("\033[F", righeStampate);

    sb.append("\r\033[K")
            .append(YELLOW).append("[CRACKING] ").append(RESET)
            .append(bar)
            .append(String.format("  %5.1f%% | %,11d t/s | ETA: %ds", progressoPerc, velocita, etaSec))
            .append("\n");

    int miniBar = 10;
    int ultimoWidth = Math.max(8, lunghezza);
    String formatoUltimo = "ultimo: %-" + ultimoWidth + "s ";

    for (int i = 0; i < numThread; i++) {
        long t = tentativiPerThread[i].get();
        String ultimo = ultimoTentativoPerThread.get(i);
        String colore = scegliColoreThread(i);
        int miniFilled = totale > 0 ? Math.min(miniBar, (int) ((double) t * miniBar / totale)) : 0;
        StringBuilder mb = new StringBuilder()
                .repeat("=", miniFilled)
                .repeat(" ", miniBar - miniFilled);

        sb.append("\r\033[K")
                .append("  ").append(colore).append(String.format("Thread-%-2d", i)).append(RESET)
                .append(" |").append(mb).append("| ")
                .append(String.format(formatoUltimo, ultimo))
                .append(String.format("tentativi: %,12d", t))
                .append("\n");
    }

    righeStampate = numThread + 1;
    IO.print(sb);
    System.out.flush();
}

/** Assegna un colore ciclico ai thread per distinguerli a colpo d'occhio */
private static String scegliColoreThread(int i) {
    String[] colori = {GREEN, BLUE, YELLOW, CYAN, RED};
    return colori[i % colori.length];
}

/** Riquadro finale con statistiche complete */
private static void stampaSuccesso(String password, long tempoNs) {
    long totale = tentativiTotali();
    double tempoSec = Math.max(1e-9, tempoNs / 1_000_000_000.0);
    double tempoMs = tempoNs / 1_000_000.0;
    long velocitaMedia = Math.round(totale / tempoSec);
    long lavoroVincitore = threadVincitore >= 0 ? tentativiPerThread[threadVincitore].get() : 0;
    double percLavoroVinc = totale > 0 ? (lavoroVincitore * 100.0 / totale) : 0;

    String valTrovata = "Thread-" + threadVincitore +
            " (" + String.format("%.1f", percLavoroVinc) + "% del lavoro)";
    String valTentativi = String.format("%,d", totale);
    String valTempo = String.format("%.2f ms", tempoMs);
    String valVelocita = String.format("%,d tentativi/sec", velocitaMedia);

    int valoreWidth = 34;
    for (String v : new String[]{password, valTrovata, valTentativi, valTempo, valVelocita}) {
        valoreWidth = Math.max(valoreWidth, v.length());
    }
    String bordo = "+" + "-".repeat(1 + 18 + 1 + valoreWidth + 1) + "+";

    IO.println();
    IO.println(GREEN + BOLD + "[+] PASSWORD TROVATA!" + RESET);
    IO.println(GREEN + bordo + RESET);
    stampaRiga("Password:", password, valoreWidth);
    stampaRiga("Trovata da:", valTrovata, valoreWidth);
    stampaRiga("Tentativi totali:", valTentativi, valoreWidth);
    stampaRiga("Tempo:", valTempo, valoreWidth);
    stampaRiga("Velocità totale:", valVelocita, valoreWidth);
    IO.println(GREEN + bordo + RESET);

    IO.println(BLUE + "\n[i] Dettaglio per thread:" + RESET);
    for (int i = 0; i < numThread; i++) {
        long t = tentativiPerThread[i].get();
        double perc = totale > 0 ? (t * 100.0 / totale) : 0;
        String marker = (i == threadVincitore) ? GREEN + " <-- VINCITORE" + RESET : "";
        System.out.printf("    Thread-%d: %,12d tentativi  (%5.1f%%)%s%n", i, t, perc, marker);
    }
}

/** Riga formattata del riquadro */
private static void stampaRiga(String etichetta, String valore, int valoreWidth) {
    String contenuto = String.format(" %-18s %-" + valoreWidth + "s ", etichetta, valore);
    IO.println(GREEN + "|" + RESET + contenuto + GREEN + "|" + RESET);
}