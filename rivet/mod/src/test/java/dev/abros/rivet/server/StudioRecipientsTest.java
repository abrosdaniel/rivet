package dev.abros.rivet.server;

import dev.abros.rivet.core.StudioCommand;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioRecipientsTest {
    private final UUID guest=UUID.randomUUID(), other=UUID.randomUUID();
    private final StudioActions.Recipients recipients=new StudioActions.Recipients();

    @Test void firstCueWaitsOnlyForItsRecipient(){
        var command=new StudioCommand("scoreboard players add StudioGuest studio_test 1");
        recipients.include(command,guest,"StudioGuest");
        recipients.include(command,other,"Other");
        assertTrue(recipients.waiting(Set.of(other),0,6000));
        assertFalse(recipients.waiting(Set.of(guest),650,6000));
    }

    @Test void broadcastWaitsForBothButNeverBeyondPreparation(){
        var command=new StudioCommand("scoreboard players add @a studio_test 1");
        recipients.include(command,guest,"StudioGuest");
        recipients.include(command,other,"Other");
        assertTrue(recipients.waiting(Set.of(guest),5999,6000));
        assertFalse(recipients.waiting(Set.of(guest),6000,6000));
        assertFalse(recipients.waiting(Set.of(guest,other),10,6000));
    }

    @Test void worldCommandNeedsNoAudience(){
        recipients.include(new StudioCommand("time set day"),guest,"StudioGuest");
        assertFalse(recipients.waiting(Set.of(),0,6000));
    }
}
