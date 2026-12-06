package jobs;

import play.db.jpa.NoTransaction;
import play.jobs.Job;
import play.jobs.OnApplicationStart;
import services.ConversationTopics;

/** Subscribes {@link ConversationTopics} to the bus, so an outlined conversation's parts close as its turns end. */
@OnApplicationStart
@NoTransaction
public class ConversationTopicsJob extends Job<Void> {

    @Override
    public void doJob() {
        ConversationTopics.install();
    }
}
