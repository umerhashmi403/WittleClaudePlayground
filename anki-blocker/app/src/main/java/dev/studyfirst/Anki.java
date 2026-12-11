package dev.studyfirst;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;

/** Calls AnkiDroid's public content provider. All calls run on a single background worker. */
final class Anki {
    static final String PACKAGE = "com.ichi2.anki";
    static final String PERMISSION = PACKAGE + ".permission.READ_WRITE_DATABASE";
    static Uri uri(String path) { return Uri.parse("content://" + PACKAGE + ".flashcards/" + path); }

    private final ContentResolver db;
    Anki(ContentResolver db) { this.db = db; }

    static final class Deck {
        final long id;
        final String name;
        final int learning, review, fresh;
        Deck(long id, String name, String counts) throws JSONException {
            this.id = id;
            this.name = name;
            JSONArray nums = new JSONArray(counts);
            learning = nums.getInt(0);
            review = nums.getInt(1);
            fresh = nums.getInt(2);
            if (learning < 0 || review < 0 || fresh < 0)
                throw new IllegalStateException("Invalid due counts.");
        }
        int due() { return Math.addExact(Math.addExact(learning, review), fresh); }
    }

    static final class Card {
        final Deck deck;
        final long note, id;
        final int ord, reps;
        final String front, back;
        final String[] intervals = new String[4];
        String key() { return note + ":" + ord + ":" + id; }
        final long started = SystemClock.elapsedRealtime();
        Card(Deck deck, long note, int ord, String times, Cursor row) throws JSONException {
            this.deck = deck;
            this.note = note;
            this.ord = ord;
            id = row.getLong(0);
            reps = row.getInt(1);
            front = row.getString(2);
            back = row.getString(3);
            JSONArray choices = new JSONArray(times);
            for (int i = 0; i < 4; i++) intervals[i] = choices.getString(i);
        }
    }

    static final class Queue {
        final Card card;
        final int due;
        Queue(List<Deck> decks, Card card) {
            this.card = card;
            this.due = decks.stream().mapToInt(Deck::due).reduce(0, Math::addExact);
        }
        boolean clear() { return card == null && due == 0; }
    }

    private Cursor query(String path, String... fields) {
        Cursor c = db.query(uri(path), fields, null, null, null);
        if (c == null) throw new IllegalStateException("AnkiDroid did not return a collection.");
        return c;
    }

    List<Deck> decks() throws JSONException {
        List<Deck> decks = new ArrayList<>();
        try (Cursor c = query("decks", "deck_id", "deck_name", "deck_count")) {
            while (c.moveToNext()) decks.add(new Deck(c.getLong(0), c.getString(1), c.getString(2)));
        }
        if (decks.isEmpty()) throw new IllegalStateException("No collection available.");
        return decks;
    }

    // Zero selects every top-level deck. Anki schedules child decks through their parent.
    Queue load(long chosen) throws JSONException {
        List<Deck> scope = new ArrayList<>();
        for (Deck deck : decks()) {
            if (chosen == 0 ? !deck.name.contains("::") : deck.id == chosen) scope.add(deck);
        }
        if (scope.isEmpty()) throw new IllegalStateException("Selected deck is missing.");
        for (Deck deck : scope) {
            if (deck.due() == 0) continue;
            Card card = next(deck);
            if (card != null) return new Queue(scope, card);
        }
        return new Queue(scope, null);
    }

    private Card next(Deck deck) throws JSONException {
        // Leave the same deck selected through grading. Restoring a different deck between
        // /schedule and update can invalidate the scheduler's current card.
        boolean selected;
        try (Cursor current = query("selected_deck", "deck_id")) {
            selected = current.moveToFirst() && current.getLong(0) == deck.id;
        }
        if (!selected) {
            ContentValues pick = new ContentValues();
            pick.put("deck_id", deck.id);
            if (db.update(uri("selected_deck"), pick, null, null) != 1)
                throw new IllegalStateException("Cannot select deck.");
        }
        try (Cursor c = query("schedule", "note_id", "ord", "next_review_times")) {
            if (!c.moveToFirst()) return null;
            long note = c.getLong(0);
            int ord = c.getInt(1);
            try (Cursor row = query(cardPath(note, ord), "_id", "reps", "question", "answer_pure")) {
                if (!row.moveToFirst()) throw new IllegalStateException("Missing card.");
                return new Card(deck, note, ord, c.getString(2), row);
            }
        }
    }

    private static String cardPath(long note, int ord) {
        return "notes/" + note + "/cards/" + ord;
    }

    // A correction is read-only. Scheduling a second review here would corrupt Anki's intervals.
    Card correction(String key) throws JSONException {
        String[] parts = key.split(":");
        long note = Long.parseLong(parts[0]);
        int ord = Integer.parseInt(parts[1]);
        try (Cursor c = query(cardPath(note, ord), "_id", "reps", "question", "answer_pure")) {
            if (!c.moveToFirst() || c.getLong(0) != Long.parseLong(parts[2]))
                throw new IllegalStateException("Missing correction card.");
            return new Card(new Deck(0, "Corrections", "[0,0,0]"), note, ord, "[0,0,0,0]", c);
        }
    }

    void answer(Card shown, int ease) throws JSONException {
        if (ease < 1 || ease > 4) throw new IllegalArgumentException("Invalid grade.");
        Card now = next(shown.deck);
        if (now == null || shown.id != now.id || shown.reps != now.reps
                || shown.note != now.note || shown.ord != now.ord)
            throw new IllegalStateException("The card changed. Refresh before grading.");
        ContentValues grade = new ContentValues();
        grade.put("note_id", shown.note);
        grade.put("ord", shown.ord);
        grade.put("answer_ease", ease);
        grade.put("time_taken", Math.min(60000L, SystemClock.elapsedRealtime() - shown.started));
        int changed = db.update(uri("schedule"), grade, null, null);
        // The provider may return 1 even when its scheduler threw an exception.
        try (Cursor c = query(cardPath(shown.note, shown.ord), "_id", "reps")) {
            if (changed != 1 || !c.moveToFirst() || c.getLong(0) != shown.id || c.getInt(1) <= shown.reps)
                throw new IllegalStateException("AnkiDroid did not confirm this grade.");
        }
    }
}
