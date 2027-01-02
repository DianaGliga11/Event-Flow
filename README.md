# EventFlow — Sistem Tranzacțional Distribuit

**EventFlow** este o aplicație Java / Spring Boot dezvoltată ca proiect academic pentru a demonstra implementarea unui **motor tranzacțional distribuit custom** peste două baze de date relaționale independente (**MySQL** și **PostgreSQL**), **fără** utilizarea framework-urilor tranzacționale automate (`@Transactional`, JTA sau XA).

Aplicația asigură proprietățile **ACID** la nivel de aplicație prin:
* controlul concurenței cu **Strict 2PL (Two-Phase Locking)**;
* detecția dinamică a deadlock-urilor cu **Wait-For Graph + DFS**;
* prevenirea deadlock-urilor prin **ordonarea resurselor** (la cumpărarea multiplă);
* atomicitatea și rollback-ul manual prin **stivă LIFO de operații compensatorii**.

---

## 1. Arhitectură și Baze de Date

Proiectul urmează o arhitectură pe trei nivele (Web/API, Business & Transaction Engine, Data Access JDBC) și deschide conexiuni JDBC directe (`DriverManager.getConnection(...)` cu `autoCommit = true`) către două SGBD-uri distincte:

* **MySQL** (date financiare și clienți):
  * `customers` — clienții platformei;
  * `ticket_orders` — comenzile de bilete;
  * `payments` — plățile asociate comenzilor.
* **PostgreSQL** (evenimente și bilete):
  * `events` — evenimentele disponibile;
  * `seats` — locurile fiecărui eveniment, prețul și statusul (`available` / `sold`);
  * `tickets` — biletele emise pentru locurile rezervate.

---

## 2. Cum s-a procedat — Mecanismele implementate

### 2.1. De ce `autoCommit = true`?
Deoarece nu folosim `@Transactional` sau XA, fiecare interogare SQL se execută și se confirmă imediat pe baza de date respectivă. Astfel, **responsabilitatea consistenței, izolării și rollback-ului** revine integral codului nostru din aplicație.

### 2.2. Strict 2PL (Two-Phase Locking)
Implementat în `LockManager`, `LockResource` și `LockType`:
* Orice operație de citire (`SELECT`) cere un **`READ` lock** (partajat între mai multe tranzacții).
* Orice operație de scriere (`INSERT` / `UPDATE` / `DELETE`) cere un **`WRITE` lock** (exclusiv).
* **Regula Strict 2PL:** tranzacția achiziționează lock-urile pe parcurs și **le eliberează pe toate o singură dată**, strict în blocul `finally`, abia după ce a făcut `COMMIT` sau după ce a terminat toate operațiile compensatorii (`ROLLBACK`).

### 2.3. Detecția Deadlock-urilor (Wait-For Graph + DFS)
Implementat în `WaitForGraph` și `DeadlockDetectedException`:
* Atunci când tranzacția $T_a$ cere un lock deținut de $T_b$, se adaugă o muchie orientată $T_a \rightarrow T_b$ în graful de așteptare.
* La fiecare așteptare se rulează un algoritm **DFS (Depth-First Search)** pentru detectarea ciclurilor.
* Dacă apare un ciclu (deadlock), tranzacția curentă este aleasă **victimă**, se aruncă `DeadlockDetectedException`, se rulează compensările LIFO, se eliberează lock-urile și cealaltă tranzacție continuă până la `COMMIT`.

### 2.4. Prevenirea Deadlock-urilor (`MultiPurchaseRequest`)
La cumpărarea mai multor locuri simultan (`POST /api/purchases/multi`), lista `seatIds` este:
1. deduplicată (`.distinct()`);
2. **sortată crescător** (`.sorted()`) înainte de achiziționarea lock-urilor `WRITE`.

Astfel, două cereri concurente care vor aceleași locuri în ordine inversă (de ex. `[4, 5]` și `[5, 4]`) vor cere lock-urile în aceeași ordine globală, evitând deadlock-ul.

### 2.5. Atomicitate și Rollback (Stivă LIFO de compensări)
Folosind interfața funcțională `CompensationAction` și o stivă `ArrayDeque<CompensationAction>`:
* Imediat după fiecare operație SQL de scriere reușită, se adaugă pe stivă acțiunea inversă exactă (de ex. după `INSERT` în `ticket_orders` se pune `DELETE FROM ticket_orders WHERE order_id = ?`; după `UPDATE seats SET status = 'sold'` se pune `UPDATE seats SET status = 'available'`).
* În caz de excepție (eroare SQL, constrângere încălcată, deadlock), `runCompensations(...)` extrage și execută acțiunile în ordine inversă (**LIFO**), fiecare pe o conexiune nouă cu `autoCommit = true`.
* În final, starea ambelor baze de date revine exact la cea dinaintea începerii tranzacției.

---

## 3. Ce conține proiectul (Structura fișierelor)

### Pachetul `database` (Obligatoriu)
* `MySqlConnection.java` & `PostgresConnection.java` — deschid conexiunile JDBC directe folosind proprietățile din `application.properties`.
* `DatabaseConnectionTest.java` — verifică la pornirea aplicației (`CommandLineRunner`) conectivitatea către MySQL și PostgreSQL și afișează statusul în consolă.

### Pachetul `transaction` (Motorul tranzacțional)
* `Transaction.java`, `TransactionManager.java`, `TransactionStatus.java` — gestiunea tranzacțiilor în memorie (`AtomicLong` pentru ID-uri) și stărilor (`ACTIVE`, `COMMITTED`, `ABORTED`).
* `LockManager.java`, `LockResource.java`, `LockType.java` — implementarea protocolului Strict 2PL.
* `WaitForGraph.java`, `DeadlockDetectedException.java` — detecția ciclurilor prin DFS.
* `CompensationAction.java` — interfața funcțională pentru acțiunile compensatorii.

### Pachetul `purchase` (Logica celor 7 cazuri de utilizare + Multi-Purchase)
* `TransactionCoordinator.java` — coordonează:
  * `purchaseTicket` (cumpărare simplă: MySQL + PostgreSQL);
  * `purchaseMultipleTickets` (cumpărare multiplă cu sortarea ID-urilor).
* `PurchaseController.java` — expune `/api/purchases` și `/api/purchases/multi`.
* `EventFlowOperationsService.java` — coordonează celelalte cazuri de utilizare:
  * `cancelTicket` (anulare bilet + eliberare loc + anulare comandă);
  * `swapSeat` (schimbare loc pe un bilet activ);
  * `transferTicket` (transfer bilet și comandă către alt client);
  * `refundPayment` (rambursare plată + anulare comandă și bilet + eliberare loc);
  * `updateEventSeatPrice` (actualizare preț locuri disponibile pentru un eveniment);
  * `getEventAvailability` (interogare distribuită read-only cu `READ` locks).
* `EventFlowOperationsController.java` — expune endpoint-urile `/api/operations/*`.
* DTO-uri (`record`): `PurchaseRequest`, `MultiPurchaseRequest`, `PurchaseResult`, `MultiPurchaseResult`, `CancelTicketRequest`, `SwapSeatRequest`, `TransferTicketRequest`, `RefundPaymentRequest`, `UpdateEventPriceRequest`.

### Monitorizare și Interfață Web
* `TransactionMonitorController.java` — endpoint-uri `/api/tx-monitor/*` pentru monitorizarea lock-urilor active, a grafului de așteptare și simularea unui deadlock între două thread-uri (`T1` și `T2`).
* `src/main/resources/static/index.html` — interfață web pentru testarea interactivă a tuturor operațiilor și vizualizarea răspunsurilor JSON în timp real.

> **Notă:** Fișierele de tip CRUD read-only (`CustomerController`, `EventController`, `OrderController`, `PaymentController`, `SeatController`, `TicketController`, serviciile, modelele și repository-urile aferente), precum și `TransactionLog` / `UndoLog`, **nu sunt necesare** pentru motorul tranzacțional distribuit.

---

## 4. Endpoint-uri REST

| Metodă | Endpoint | Descriere |
| :--- | :--- | :--- |
| `POST` | `/api/purchases` | Cumpără un singur bilet (MySQL + PostgreSQL) |
| `POST` | `/api/purchases/multi` | Cumpără mai multe bilete simultan (cu sortare `seatIds`) |
| `POST` | `/api/operations/cancel-ticket` | Anulează bilet, eliberează loc, anulează comandă |
| `POST` | `/api/operations/swap-seat` | Schimbă locul unui bilet cu un alt loc `available` |
| `POST` | `/api/operations/transfer-ticket` | Transferă biletul și comanda către un alt client |
| `POST` | `/api/operations/refund-payment` | Rambursare plată, anulare comandă și bilet, eliberare loc |
| `POST` | `/api/operations/update-price` | Actualizează prețul locurilor `available` dintr-un eveniment |
| `GET` | `/api/operations/availability?eventId=X&customerId=Y` | Interogare disponibilitate (doar `READ` locks) |
| `GET` | `/api/tx-monitor/locks/count` | Numărul curent de lock-uri active |
| `GET` | `/api/tx-monitor/wait-for-graph` | Graful de așteptare curent |
| `POST` | `/api/tx-monitor/test/deadlock` | Simulează un deadlock între `T1` și `T2` |

---

## 5. Dificultăți întâmpinate și cum au fost rezolvate

1. **Încălcarea constrângerilor `CHECK` din MySQL la `refund-payment`**
   * *Problemă:* `refundPayment` a eșuat cu `Check constraint 'chk_amount_status' is violated` și apoi `Check constraint 'chk_order_status' is violated`, deoarece încerca să seteze `'cancelled'` pe `payments` și apoi `'refunded'` pe `ticket_orders`.
   * *Cauză:* Conform definiției tabelelor (`SHOW CREATE TABLE`), `payments` acceptă doar `('pending','completed','failed','refunded')`, iar `ticket_orders` acceptă doar `('pending','confirmed','cancelled')`.
   * *Rezolvare:* Am aliniat statusurile în `EventFlowOperationsService.refundPayment()`: `payments` $\rightarrow$ `'refunded'`, `ticket_orders` $\rightarrow$ `'cancelled'`, `tickets` $\rightarrow$ `'cancelled'`, `seats` $\rightarrow$ `'available'`.

2. **Constrângerea `UNIQUE` pe `seat_id` în PostgreSQL (`tickets_seat_id_key`)**
   * *Problemă:* La testarea `POST /api/purchases/multi`, după crearea comenzii și plății în MySQL și rezervarea locului în PostgreSQL, inserarea biletului a eșuat cu `duplicate key value violates unique constraint "tickets_seat_id_key"`.
   * *Ce a demonstrat:* A fost cea mai bună validare reală a rollback-ului — sistemul a rulat automat toate cele 4 acțiuni compensatorii în ordine LIFO (restaurare loc, revenire comandă la `'pending'`, ștergere plată, ștergere comandă), eliberând lock-urile și lăsând bazele de date curate.
   * *Rezolvare:* Pentru testele de succes s-au adăugat locuri noi libere (fără bilete vechi asociate) sau s-au curățat biletele anulate.

3. **Eroare `404 Not Found` la apelul din browser**
   * *Problemă:* La primul test din interfață s-a primit un `404 Not Found` HTML.
   * *Cauză:* Pagina `index.html` fusese deschisă direct sau de pe alt port decât serverul Spring Boot (`http://localhost:8080/`).
   * *Rezolvare:* Accesarea aplicației direct la `http://localhost:8080/` după pornirea completă a serverului Spring Boot.

4. **Asociere greșită `(event_id, seat_id)` la testare**
   * *Problemă:* `POST /api/purchases` a returnat `Seat is not available for this event`.
   * *Rezolvare:* Verificarea ID-urilor reale generate de auto-increment prin `SELECT event_id, seat_id, seat_number, price, status FROM seats WHERE status = 'available' ORDER BY event_id, seat_id;`.

5. **Eliminarea claselor nefolosite**
   * *Problemă:* `TransactionLog` și `UndoLog` rămăseseră în proiect după trecerea la ID-uri în memorie (`AtomicLong`) și compensări LIFO.
   * *Rezolvare:* Ștergerea lor pentru a păstra arhitectura simplă și clară.

---

## 6. Cum trebuie rulat și testat proiectul

### Cerințe preliminare
* Java 17+ și Maven (sau IntelliJ IDEA)
* Server **MySQL** pornit și schema cu tabelele `customers`, `ticket_orders`, `payments`
* Server **PostgreSQL** pornit și schema cu tabelele `events`, `seats`, `tickets`

### Pașii de pornire
1. Verifică datele de conectare (`url`, `username`, `password`) pentru MySQL și PostgreSQL în `src/main/resources/application.properties`.
2. (Opțional) Populează date de test în ambele baze de date cu scripturile SQL pentru evenimente, locuri `'available'` și clienți.
3. Rulează clasa principală `EventFlowApplication`.
4. Confirmă în consolă mesajele:
   ```text
   [SUCCESS] PostgreSQL connected to: ...
   [SUCCESS] MySQL connected to: ...
   ```
5. Deschide browserul la **`http://localhost:8080/`**.

### Teste recomandate pentru demonstrație
1. **Cumpărare simplă** (`POST /api/purchases`): verifică în consolă achiziționarea lock-urilor, crearea comenzii/plății/biletului și `Committed`.
2. **Multi-Purchase** (`POST /api/purchases/multi`): cumpără 2-3 locuri libere dintr-un singur click; observă sortarea ID-urilor în log-uri.
3. **Rollback real**: încearcă un Multi-Purchase cu un loc liber și unul deja vândut — verifică în consolă `[ROLLBACK] Running ... compensating actions` și că locul liber rămâne `'available'`.
4. **Rambursare plată / Anulare bilet**: verifică modificarea sincronizată pe MySQL și PostgreSQL.
5. **Update Price**: actualizează prețul locurilor `'available'` ale unui eveniment.
6. **Detecție Deadlock**: apasă butonul **Simulează Deadlock** de 2-3 ori; vei observa că uneori `T1`, alteori `T2` este aleasă dinamic victimă (`ABORTED`), iar cealaltă tranzacție face `COMMIT`.
7. **Verificare curățenie**: la final, `GET /api/tx-monitor/locks/count` trebuie să returneze `0`, iar `GET /api/tx-monitor/wait-for-graph` trebuie să returneze `{}`.
