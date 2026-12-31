package net.skycomposer.sgc.gateway.operations.internal.adapter.raft;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import net.skycomposer.sgc.gateway.BackgroundJobs;
import net.skycomposer.sgc.gateway.BackgroundWork;
import net.skycomposer.sgc.gateway.LeaderJob;
import net.skycomposer.sgc.gateway.LeaderJobSettings;
import net.skycomposer.sgc.gateway.LeaderOnlyJobs;
import net.skycomposer.sgc.testsupport.TestCertificateAuthority;

/**
 * Leader-only jobs on three peers of the instance group, each with its own shared scheduler, as three gateway instances
 * run them (ADR-196): a job runs on the leader only, never on two instances at once, moves to another instance when the
 * leader stops, its committed heartbeat is read on every instance, and a job that keeps failing locally transfers the
 * leadership.
 */
class LeaderElectionIT {
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final Duration INTERVAL = Duration.ofMillis(100);
    /**
     * Two of the longest elections (twice the minimum timeout each), since two followers that time out together split
     * their votes and elect again, one interval to the next run, and its start.
     */
    private static final Duration TAKEOVER = InstanceGroupPeers.ELECTION_TIMEOUT.multipliedBy(4).plus(INTERVAL)
            .plusMillis(400);
    private final List<Run> runs = Collections.synchronizedList(new ArrayList<>());
    private final List<SimpleAsyncTaskScheduler> schedulers = new ArrayList<>();
    private final List<LeaderOnlyJobs> registrars = new ArrayList<>();

    @AfterEach
    void stopTheSchedulers() {
        registrars.forEach(LeaderOnlyJobs::close);
        schedulers.forEach(SimpleAsyncTaskScheduler::close);
    }

    // [itest -> dsn~raft-groups-coordinate-the-gateway~1]
    @Test
    void runsAJobOnOneInstanceAtATimeAndMovesItWhenTheLeaderStops(@TempDir final Path directory) {
        try (InstanceGroupPeers peers = peers(directory)) {
            final String leader = peers.awaitLeader(WAIT).orElseThrow();
            for (final String peer : peers.ids()) {
                register(peers, peer, () -> work(peer));
            }
            assertThat(InstanceGroupPeers.await(() -> runs.size() >= 5, WAIT)).isTrue();
            assertThat(snapshot()).extracting(Run::peer).containsOnly(leader);
            final String follower = peers.ids().stream().filter(id -> !id.equals(leader)).findFirst().orElseThrow();
            assertThat(InstanceGroupPeers.await(() -> peers.leaderElection(follower).lastSuccess("sweep").isPresent(),
                    WAIT)).as("a follower reads the committed heartbeat").isTrue();

            final long stopped = System.nanoTime();
            peers.stop(leader);
            assertThat(InstanceGroupPeers.await(() -> snapshot().stream().anyMatch(run -> !run.peer().equals(leader)),
                    WAIT)).isTrue();
            final Run takeover = snapshot().stream().filter(run -> !run.peer().equals(leader)).findFirst().orElseThrow();
            assertThat(Duration.ofNanos(takeover.start() - stopped)).as("the takeover").isLessThan(TAKEOVER);

            final List<Run> all = snapshot();
            for (int index = 1; index < all.size(); ++index) {
                assertThat(all.get(index).start()).as("no run starts before the one before it ended")
                        .isGreaterThanOrEqualTo(all.get(index - 1).end());
            }
        }
    }

    // [itest -> dsn~raft-groups-coordinate-the-gateway~1]
    @Test
    void transfersTheLeadershipWhenAJobKeepsFailingLocally(@TempDir final Path directory) {
        try (InstanceGroupPeers peers = peers(directory)) {
            final String failing = peers.awaitLeader(WAIT).orElseThrow();
            for (final String peer : peers.ids()) {
                register(peers, peer, () -> {
                    if (peer.equals(failing)) {
                        throw new IllegalStateException("broken on " + peer);
                    }
                    work(peer);
                });
            }
            assertThat(InstanceGroupPeers.await(() -> !runs.isEmpty(), WAIT)).as("another instance took over").isTrue();
            assertThat(snapshot()).extracting(Run::peer).doesNotContain(failing);
            assertThat(peers.awaitLeader(WAIT)).isPresent().get().isNotEqualTo(failing);
        }
    }

    private static InstanceGroupPeers peers(final Path directory) {
        final InstanceGroupPeers peers = InstanceGroupPeers.of(directory, 3, TestCertificateAuthority.instances())
                .with(LeaderJobHeartbeats::new);
        peers.startAll();
        return peers;
    }

    private void register(final InstanceGroupPeers peers, final String peer, final LeaderJob job) {
        final SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
        scheduler.setVirtualThreads(true);
        schedulers.add(scheduler);
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final LeaderOnlyJobs registrar = new LeaderOnlyJobs(new BackgroundWork(scheduler, new SimpleAsyncTaskExecutor(),
                new BackgroundJobs(Clock.systemUTC(), registry)), peers.leaderElection(peer), Clock.systemUTC(), registry);
        registrars.add(registrar);
        registrar.register(new LeaderJobSettings("sweep", INTERVAL, Duration.ofSeconds(10)), job);
    }

    private void work(final String peer) {
        final long start = System.nanoTime();
        LockSupport.parkNanos(Duration.ofMillis(30).toNanos());
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        runs.add(new Run(peer, start, System.nanoTime()));
    }

    private List<Run> snapshot() {
        synchronized (runs) {
            return runs.stream().sorted(Comparator.comparingLong(Run::start)).toList();
        }
    }

    private record Run(String peer, long start, long end) {
    }
}
