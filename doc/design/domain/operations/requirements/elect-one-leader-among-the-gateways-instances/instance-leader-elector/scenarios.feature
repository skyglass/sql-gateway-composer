Feature: instance-leader-elector
  The gateway's instances must elect exactly one leader among themselves, elect another within three election timeouts when it stops, and keep every entry that a majority of them acknowledged when any one instance is lost; an instance that knows no leader must report itself not ready, and every instance must show the leader, its term, and the peers in its readiness details and metrics, so that an operator sees who leads.

  @id:scn~operations.instance-leader-elector-elects-exactly-one-leader~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Elect exactly one leader and show it on every instance
    When three gateway instances start as one group with the installation's certificate
    Then exactly one of them is the leader
    And every instance shows the same leader and term, and the three peers, in its readiness details and its metrics

  @id:scn~operations.instance-leader-elector-elects-another-leader-when-the-leader-stops~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Elect another leader when the leader stops
    Given three gateway instances elected a leader
    When the leader stops
    Then another instance becomes the leader within three election timeouts, in a later term

  @id:scn~operations.instance-leader-elector-keeps-an-acknowledged-entry-when-an-instance-is-lost~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Keep an acknowledged entry when an instance is lost
    Given three gateway instances elected a leader
    And a follower proposed an entry and it was acknowledged
    When the leader stops
    Then the remaining instances have applied the entry once

  @Slow
  @id:scn~operations.instance-leader-elector-reports-not-ready-without-a-leader~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Report not ready while no leader is known
    Given three gateway instances elected a leader
    When two of the three instances stop
    Then the remaining instance reports itself not ready and names the instance group
    And a proposal on it fails with an error code whose mitigation names the majority of the peers

  @id:scn~operations.instance-leader-elector-restores-its-state-after-a-restart~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Restore the applied state after every instance restarts
    Given three gateway instances applied five entries and took a snapshot after the third
    When every instance restarts
    Then every instance's applied state equals the state before the restart

  @id:scn~operations.instance-leader-elector-lets-a-peer-without-storage-catch-up-before-it-votes~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Let a peer that lost its storage catch up before it votes
    Given three gateway instances applied five entries
    When a follower loses its storage and starts again
    Then it rejoins as a listener, applies the five entries, and only then becomes a follower that votes

  @Slow
  @id:scn~operations.instance-leader-elector-refuses-a-peer-without-the-installations-certificate~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Refuse a peer without the installation's certificate
    Given three gateway instances elected a leader
    When a process with another certificate tries to join the group and read its entries
    Then its connection is refused and the group still has three peers

  @id:scn~operations.instance-leader-elector-refuses-an-entry-larger-than-metadata~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Refuse an entry that is larger than metadata
    Given three gateway instances elected a leader
    When an instance proposes an entry of 65 KiB
    Then the proposal is refused with an error code whose mitigation says to keep the data in object storage
    And no instance applied it

  @id:scn~operations.instance-leader-elector-runs-a-single-peer-alone~1
  # Covers: req~elect-one-leader-among-the-gateways-instances~1
  # Covers: uc~operations.instance-leader-elector~1
  # Needs: at
  Scenario: Run a single instance alone in development
    Given one gateway instance is configured without peers
    When it starts
    Then it is the leader of its own group and reports itself ready
