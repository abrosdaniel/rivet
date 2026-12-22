CREATE INDEX community_events_delivered_expiry ON community_events(created,id) WHERE delivered;
