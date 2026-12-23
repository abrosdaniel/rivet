package dev.abros.rivet.core;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class StudioPostgresTest {
    @Test void partsReopenQuotaRetryAndDelete()throws Exception{
        var seq=StudioScaleTest.big();
        var owner=seq.owner();
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            assertEquals(seq.version(1),store.save(owner,seq));
            assertEquals(seq.version(1),store.save(owner,seq));
        }
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            var first=store.openSequence(owner,seq.id());
            assertEquals(seq.version(1),first);
            var wide=new StudioSequence(2,first.id(),owner,1,"Wide",first.length(),false,first.anchors(),
                first.tracks(),first.camera(),new StudioSequence.Organization(Map.of("All",java.util.stream.IntStream.range(0,15000)
                    .mapToObj(i->UUID.randomUUID()).collect(java.util.stream.Collectors.toSet())),Map.of()));
            assertThrows(StudioStore.ProjectLimit.class,()->new StudioStore(db,1).save(owner,wide));
            assertEquals(first,store.openSequence(owner,seq.id()));
            store.save(owner,first.withCamera(null));
            assertEquals(first.withCamera(null).version(2),store.openSequence(owner,seq.id()));
            store.manage(owner,seq.id(),2,StudioStore.Action.DELETE_ACTIVE);
            assertThrows(NoSuchElementException.class,()->store.openSequence(owner,seq.id()));
        }
    }

    @Test void activeDeletionRequiresOwnerRevisionAndActiveState()throws Exception{
        var doc=StudioSequenceTest.sample();
        var owner=doc.owner();var id=doc.id();
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            store.save(owner,doc);
            var delete=StudioStore.Action.DELETE_ACTIVE;
            assertThrows(ConcurrentModificationException.class,()->store.manage(UUID.randomUUID(),id,1,delete));
            assertThrows(ConcurrentModificationException.class,()->store.manage(owner,id,2,delete));
            store.manage(owner,id,1,StudioStore.Action.ARCHIVE);
            assertThrows(ConcurrentModificationException.class,()->store.manage(owner,id,2,delete));
            store.manage(owner,id,2,StudioStore.Action.RESTORE);
            assertThrows(ConcurrentModificationException.class,()->store.manage(owner,id,1,delete));
            store.manage(owner,id,3,delete);
            assertTrue(store.list(owner,2).isEmpty());
            assertTrue(store.list(owner,2,true).isEmpty());
            assertThrows(ConcurrentModificationException.class,()->store.manage(owner,id,3,delete));
        }
    }
    @Test void legacyRowsCannotExhaustTheVisibleProjectList()throws Exception{
        var legacy=StudioEffectTest.project();
        var sample=StudioSequenceTest.sample();
        var owner=legacy.owner();
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            store.save(owner,legacy);
            StudioSequence last=null;
            for(int i=0;i<32;i++){
                last=new StudioSequence(2,UUID.randomUUID(),owner,0,"Editor "+i,5000,false,List.of(),sample.tracks(),null,sample.organization());
                store.save(owner,last);
            }
            assertEquals(32,store.list(owner,2).size());
            assertEquals(1,store.list(owner,1).size());
            assertEquals(last.version(1),store.save(owner,last));
            assertEquals(last.version(2),store.save(owner,last.version(1)));
            var extra=new StudioSequence(2,UUID.randomUUID(),owner,0,"Overflow",5000,false,List.of(),sample.tracks(),null,sample.organization());
            assertEquals(extra.version(1),store.save(owner,extra));
            assertEquals(33,store.list(owner,2).size());
            var id=last.id();
            store.manage(owner,id,2,StudioStore.Action.ARCHIVE);
            store.save(owner,extra);
            store.manage(owner,id,3,StudioStore.Action.RESTORE);
            assertEquals(33,store.list(owner,2).size());
        }
    }

    @Test void archiveUpgradeAndStaleActions()throws Exception{
        var seq=StudioSequenceTest.sample();
        var owner=seq.owner();
        var id=seq.id();
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            store.save(owner,seq);
            db.transaction(()->{
                try(var q=db.connection().createStatement()){
                    q.execute("ALTER TABLE studio_projects DROP COLUMN archived");
                    q.execute("DELETE FROM schema_versions WHERE version>=15");
                }
                DatabaseMigrations.apply(db);
                return null;
            });
            assertEquals(seq.version(1),store.openSequence(owner,id));
            assertThrows(ConcurrentModificationException.class,()->store.manage(owner,id,1,StudioStore.Action.DELETE));
            store.manage(owner,id,1,StudioStore.Action.ARCHIVE);
            assertTrue(store.list(owner,2).isEmpty());
            assertThrows(NoSuchElementException.class,()->store.openSequence(owner,id));
            assertThrows(ConcurrentModificationException.class,()->store.save(owner,seq.version(1)));
        }
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            assertEquals(2,store.list(owner,2,true).getFirst().revision());
            assertThrows(ConcurrentModificationException.class,()->store.manage(UUID.randomUUID(),id,2,StudioStore.Action.DELETE));
            store.manage(owner,id,2,StudioStore.Action.RESTORE);
            assertEquals(seq.version(3),store.openSequence(owner,id));
            store.manage(owner,id,3,StudioStore.Action.ARCHIVE);
            assertThrows(ConcurrentModificationException.class,()->store.manage(owner,id,2,StudioStore.Action.DELETE));
            store.manage(owner,id,4,StudioStore.Action.DELETE);
            assertTrue(store.list(owner,2,true).isEmpty());
        }
    }

    @Test void compressedSequenceRestart()throws Exception{
        var seq=StudioMotionTest.fullTimeline();
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            assertEquals(seq.version(1),store.save(seq.owner(),seq));
            assertEquals(seq.version(1),store.save(seq.owner(),seq));
        }
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            assertEquals(seq.id(),store.list(seq.owner(),2).getFirst().id());
            var loaded=store.openSequence(seq.owner(),seq.id());
            assertEquals(seq.version(1),loaded);
            assertEquals(seq.version(2),store.save(seq.owner(),loaded));
        }
    }

    @Test void sequenceRestart()throws Exception{
        var seq=StudioSequenceTest.sample();
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            assertEquals(seq.version(1),store.save(seq.owner(),seq));
            assertTrue(store.list(seq.owner()).isEmpty());
            assertEquals(seq.id(),store.list(seq.owner(),2).getFirst().id());
        }
        try(var db=new PgDatabase(TestDatabase.settings())){
            var store=new StudioStore(db);
            assertEquals(seq.version(1),store.openSequence(seq.owner(),seq.id()));
            assertThrows(NoSuchElementException.class,()->store.openSequence(UUID.randomUUID(),seq.id()));
        }
    }

    @Test void mediaAndEffectAfterRestart() throws Exception {
        var p=StudioEffectTest.project();
        try(var db=new PgDatabase(TestDatabase.settings())){
            new StudioStore(db).save(p.owner(),p);
        }
        try(var db=new PgDatabase(TestDatabase.settings())){
            assertEquals(p.version(1),new StudioStore(db).open(p.owner(),p.id()));
        }
    }

    @Test void upgradeAndRestart() throws Exception {
        var p=StudioTest.project();
        try(var db=new PgDatabase(TestDatabase.settings())) {
            db.transaction(()->{
                try(var q=db.connection().createStatement()) {
                    q.execute("DROP TABLE studio_project_parts,studio_projects");
                    q.execute("DELETE FROM schema_versions WHERE version>=14");
                }
                DatabaseMigrations.apply(db);
                return null;
            });
            var store=new StudioStore(db);
            assertEquals(p.version(1),store.save(p.owner(),p));
            assertEquals(p.version(1),store.save(p.owner(),p));
            assertThrows(SecurityException.class,()->store.save(UUID.randomUUID(),p));
            assertThrows(NoSuchElementException.class,()->store.open(UUID.randomUUID(),p.id()));
            store.save(p.owner(),p.version(1));
            assertThrows(ConcurrentModificationException.class,()->store.save(p.owner(),p));
        }
        try(var db=new PgDatabase(TestDatabase.settings())) {
            var store=new StudioStore(db);
            assertEquals(1,store.list(p.owner()).size());
            assertEquals(p.version(2),store.open(p.owner(),p.id()));
        }
    }
}
