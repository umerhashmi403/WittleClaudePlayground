package dev.studyfirst;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import java.util.Set;

public final class BridgeChecks extends ContentResolver {
    long selected = 9, note = 111;
    int reps, grades, selections, due=2;
    boolean wait, silent, offline, nullDeck, rejected;
    static int count;
    static void check(boolean result, String name) {
        if (!result) throw new AssertionError(name);
        System.out.println("PASS " + name);
        count++;
    }
    interface Task { void run() throws Exception; }
    static void refused(Task task, String name) throws Exception {
        try { task.run(); throw new AssertionError("expected exception " + name); }
        catch (IllegalArgumentException|IllegalStateException expected) {check(true,name);}
    }
    @Override public Cursor query(Uri u,String[] fields,String sel,String[] args,String order) {
        String path=u.value().replace("content://com.ichi2.anki.flashcards/","");
        switch(path) {
            case "decks":
                if (offline) return null;
                if (nullDeck) return new Cursor();
                return new Cursor(new Object[]{1L,"Languages","[0,"+due+",0]"},
                                  new Object[]{2L,"Languages::Spanish","[0,"+due+",0]"},
                                  new Object[]{3L,"Math","[0,0,0]"});
            case "selected_deck": return new Cursor(new Object[]{selected});
            case "schedule":
                if (wait||selected==3L||due==0) return new Cursor();
                return new Cursor(new Object[]{note,1,"[1m,6m,10m,4d]"});
            default:
                if (!path.equals("notes/"+note+"/cards/1")) throw new AssertionError(path);
                return new Cursor(new Object[]{note+900, reps, "question", "answer"});
        }
    }
    @Override public int update(Uri u,ContentValues vals,String sel,String[] args) {
        if (u.equals(Anki.uri("selected_deck"))) {
            selected=(long)vals.get("deck_id");selections++;return 1;
        }
        if (!u.equals(Anki.uri("schedule")) || !vals.keySet().equals(Set.of("note_id","ord","time_taken","answer_ease"))
                || (long)vals.get("note_id")!=note || (int)vals.get("ord")!=1) throw new AssertionError(u);
        if (rejected) return 0;
        if (!silent) {
            reps++; grades++;
            if ((int)vals.get("answer_ease")!=1) due--;
        }
        return 1;
    }
    public static void main(String[] args) throws Exception {
        BridgeChecks db = new BridgeChecks();
        Anki a=new Anki(db);
        Context ctx=new Context();
        Plan p=new Plan(ctx);
        Set<String> apps=Set.of("video");
        long day=Plan.today();
        check(!p.configure(true,0,"all",Set.of()),"No empty target list");
        check(p.configure(true,0,"all",apps),"Activate");
        check(p.blocked("video") && p.blocked(Anki.PACKAGE) && !p.blocked("phone"),"Scope while active");
        Anki.Queue q=a.load(0);
        check(q.due==2 && q.card.deck.id==1 && db.selected==1,"No double count of nested decks");
        check(a.load(3).clear(),"Single deck scoped queue");
        check(!p.finish(day,3,a.load(3)),"Wrong deck cannot unlock");
        check(!p.configure(false,0,"all",apps),"Reject deactivation");
        check(!p.configure(true,3,"Math",Set.of("other")),"Reject scope changes");
        check(!p.finish(day,0,q),"Outstanding cards");
        db.wait=true;
        Anki.Queue waiting=a.load(0);
        check(waiting.card==null && !waiting.clear() && !p.finish(day,0,waiting),"Waiting for learning");
        db.wait=false;
        db.silent=true;
        refused(()->a.answer(q.card,4),"Provider returned 1 without recording grade");
        db.silent=false; db.rejected=true;
        refused(()->a.answer(q.card,4),"Provider rejected grade");
        db.rejected=false;
        db.note++;
        refused(()->a.answer(q.card,3),"Stale card rejected");
        db.note--;
        refused(()->a.answer(q.card,0),"Invalid grade");
        db.offline=true;
        refused(()->a.load(0),"Null cursor");
        db.offline=false;db.nullDeck=true;
        refused(()->a.load(0),"Missing collection");
        db.nullDeck=false;
        refused(()->a.load(999),"Missing selected deck");
        int selections=db.selections;
        a.answer(q.card,1);
        p.record(day, q.card, false, false);
        check(p.score(day).total()==1 && p.score(day).percent()==0,"Miss counted");
        check(db.selections==selections,"Do not reshuffle the already selected deck");
        check(db.grades==1 && !a.load(0).clear(),"Again leaves queue pending");
        refused(()->a.answer(q.card,4),"Old reps prevent duplicate submit");
        a.answer(a.load(0).card,4);
        p.record(day, q.card, true, false);
        check(p.score(day).percent()==0,"No padding with repetitions");
        check(a.load(0).due==1 && new Plan(ctx).locked(),"Partial progress still locked after reopening");
        a.answer(a.load(0).card,3);
        check(a.load(0).clear(),"Queue empty");
        check(!p.finish(day-1,0,a.load(0)),"Late result cannot unlock");
        check(!p.finish(day,0,a.load(0)) && p.blocked("video"),"Low score after queue empty");
        int writes=db.grades;
        Anki.Card retry=a.correction(p.score(day).missed.iterator().next());
        p.record(day,retry,true,true);
        check(p.score(day).percent()==100 && db.grades==writes,"Read-only correction");
        check(p.finish(day,0,a.load(0)) && !p.locked(),"Complete queue unlocks");
        check(!new Plan(ctx).blocked(Anki.PACKAGE) && !p.blocked("video"),"Both packages reopened");
        check(p.configure(true,3,"Math",apps),"Plan edits after finish");
        ctx.getSharedPreferences("study-plan",0).edit().putLong("done",day-1).apply();
        check(p.locked() && !p.configure(false,3,"Math",apps),"Prior receipt expired and stale editor rejected");
        Context isolated = new Context();
        Plan protectedPlan = new Plan(isolated);
        check(!protectedPlan.configure(true,0,"all",Set.of(Plan.SETTINGS_GATE)), "Never block SettingsGate");
        check(!protectedPlan.saveRules(101,false,2,127,300,600,""), "No invalid scores");
        check(!protectedPlan.saveRules(80,false,16,127,300,600,""), "No empty password");
        check(!protectedPlan.saveRules(80,false,4,0,300,600,""), "No empty schedules");
        String hash = Password.create("example_test".toCharArray());
        check(!hash.contains("example_test"),"Salted verifier");
        check(protectedPlan.saveRules(75,true,16,127,300,600,hash),"Password-only edit rule");
        check(protectedPlan.configure(true,0,"all",apps),"Enable protected plan");
        check(protectedPlan.blocked(Anki.PACKAGE) && !protectedPlan.authenticate("wrong".toCharArray()),"Wrong password");
        check(protectedPlan.authenticate("example_test".toCharArray()),"Password accepted");
        check(!protectedPlan.blocked(Anki.PACKAGE) && protectedPlan.blocked("video"),"Password cannot release paused apps");
        check(!protectedPlan.canConfigure(),"Password cannot weaken an unfinished plan");
        Plan.endSession();
        check(protectedPlan.blocked(Anki.PACKAGE),"End password session");
        check(protectedPlan.finish(day,0,a.load(0)) && !protectedPlan.blocked("video"),"Practice releases selected apps");
        check(protectedPlan.blocked(Anki.PACKAGE) && !protectedPlan.canConfigure(),"Editing can stay locked after practice");
        System.out.println("PASS "+count+" simulated integration checks");
    }
}
