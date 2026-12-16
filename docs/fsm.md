# Plane state machine

Generated from the real machine by FsmDiagramTest (KStateMachine's Mermaid export), one diagram per region.
Transitions whose target is chosen at run time are not shown. Do not edit by hand.

## vertical

```mermaid
stateDiagram-v2
state vertical {
    V_INIT
    V_OWN
    V_ASSIGNED
    V_VIA_STAR
    
    [*] --> V_INIT
    V_INIT --> V_ASSIGNED : AssignAltEvent
    V_INIT --> V_VIA_STAR : ViaStarEvent
    V_OWN --> V_ASSIGNED : AssignAltEvent
    V_OWN --> V_VIA_STAR : ViaStarEvent
    V_ASSIGNED --> V_ASSIGNED : AssignAltEvent
    V_ASSIGNED --> V_VIA_STAR : ViaStarEvent
    V_ASSIGNED --> V_OWN : ReleaseAltEvent
    V_VIA_STAR --> V_ASSIGNED : AssignAltEvent
    V_VIA_STAR --> V_VIA_STAR : ViaStarEvent
    V_VIA_STAR --> V_OWN : ReleaseViaEvent
}
```

## speed

```mermaid
stateDiagram-v2
state speed {
    SPEED_OWN
    SPEED_ASSIGNED
    SPEED_UNRESTRICTED
    
    [*] --> SPEED_OWN
    SPEED_OWN --> SPEED_ASSIGNED : AssignSpeedEvent
    SPEED_OWN --> SPEED_UNRESTRICTED : NoSpeedRestrictionEvent
    SPEED_ASSIGNED --> SPEED_ASSIGNED : AssignSpeedEvent
    SPEED_ASSIGNED --> SPEED_OWN : ReleaseSpeedEvent
    SPEED_ASSIGNED --> SPEED_UNRESTRICTED : NoSpeedRestrictionEvent
    SPEED_ASSIGNED --> SPEED_OWN : ResumeNormalSpeedEvent
    SPEED_UNRESTRICTED --> SPEED_ASSIGNED : AssignSpeedEvent
    SPEED_UNRESTRICTED --> SPEED_OWN : ResumeNormalSpeedEvent
    SPEED_UNRESTRICTED --> SPEED_UNRESTRICTED : ReleaseSpeedEvent
}
```

## radio

```mermaid
stateDiagram-v2
state radio {
    state request {
        REQ_IDLE
        REQ_REQUESTED
        REQ_COOLDOWN
        REQ_EXPECT_LATER
        
        [*] --> REQ_IDLE
        REQ_IDLE --> REQ_REQUESTED : RequestMadeEvent
        REQ_REQUESTED --> REQ_REQUESTED : RequestMadeEvent
        REQ_REQUESTED --> REQ_IDLE : RequestGrantedEvent
        REQ_COOLDOWN --> REQ_IDLE : RequestClockEvent
        REQ_EXPECT_LATER --> REQ_IDLE : RequestClockEvent
    }
    state report {
        REPORT_QUIET
        REPORT_AWAITING
        
        [*] --> REPORT_QUIET
        REPORT_QUIET --> REPORT_AWAITING : ReportSentEvent
        REPORT_AWAITING --> REPORT_AWAITING : ReportSentEvent
        REPORT_AWAITING --> REPORT_QUIET : ReportAckEvent
        REPORT_AWAITING --> REPORT_QUIET : ReportLapsedEvent
    }
    state readback {
        READBACK_GOOD
        READBACK_MISHEARD
        
        [*] --> READBACK_GOOD
        READBACK_GOOD --> READBACK_MISHEARD : MisheardEvent
        READBACK_MISHEARD --> READBACK_MISHEARD : MisheardEvent
        READBACK_MISHEARD --> READBACK_GOOD : ReadbackCorrectEvent
    }
    state contact {
        NOT_CONTACTED
        ON_FREQUENCY
        
        [*] --> NOT_CONTACTED
        NOT_CONTACTED --> ON_FREQUENCY : InitialCallEvent
    }
    state calls {
        CALLS
        
        [*] --> CALLS
        CALLS --> CALLS : CallMadeEvent
        CALLS --> CALLS : ReArmEvent
        CALLS --> CALLS : HigherAskedEvent
    }
    state due {
        NOTHING_DUE
        CALL_DUE
        
        [*] --> NOTHING_DUE
        NOTHING_DUE --> CALL_DUE : CallDueEvent
        CALL_DUE --> CALL_DUE : CallDueEvent
    }
    state deviation {
        DEV_NONE
        DEV_REQUESTED
        
        [*] --> DEV_NONE
        DEV_NONE --> DEV_REQUESTED : DevRequestEvent
        DEV_REQUESTED --> DEV_REQUESTED : DevRequestEvent
        DEV_REQUESTED --> DEV_NONE : DevAnsweredEvent
    }
    state level {
        LEVEL_NOT_DUE
        LEVEL_DUE
        
        [*] --> LEVEL_NOT_DUE
        LEVEL_NOT_DUE --> LEVEL_DUE : LevelReportDueEvent
        LEVEL_DUE --> LEVEL_DUE : LevelReportDueEvent
        LEVEL_DUE --> LEVEL_NOT_DUE : LevelReportedEvent
    }
    
}
```

## ownership

```mermaid
stateDiagram-v2
state ownership {
    UNASSIGNED
    OURS
    AI_APPROACH
    AI_DEPARTURE
    TRANSFERRED
    
    [*] --> UNASSIGNED
    OURS --> TRANSFERRED : TransferEvent
    AI_APPROACH --> TRANSFERRED : TransferEvent
    AI_DEPARTURE --> TRANSFERRED : TransferEvent
    TRANSFERRED --> [*]
}
```

## ground

```mermaid
stateDiagram-v2
state ground {
    AIRBORNE
    ROLLOUT
    TAXI_IN
    PARKED
    GONE
    
    [*] --> AIRBORNE
    AIRBORNE --> ROLLOUT : TouchdownEvent
    ROLLOUT --> TAXI_IN : ExitReachedEvent
    TAXI_IN --> PARKED : AtStandEvent
    PARKED --> GONE : ShutdownEvent
    GONE --> [*]
}
```

## flight

```mermaid
stateDiagram-v2
state flight {
    state IN_FLIGHT {
        state NAV {
            ON_STAR
            VECTORED
            DIRECT
            APPROACH_TRANSITION
            state HOLDING {
                HOLD_ENTRY
                HOLD_OUTBOUND
                HOLD_INBOUND
                
                [*] --> HOLD_ENTRY
                HOLD_ENTRY --> HOLD_OUTBOUND : Sensed
                HOLD_OUTBOUND --> HOLD_INBOUND : Sensed
                HOLD_INBOUND --> HOLD_OUTBOUND : Sensed
            }
            DEVIATING
            CLEARED
            
            [*] --> ON_STAR
            ON_STAR --> ON_STAR : DirectEvent
            ON_STAR --> ON_STAR : StarEvent
            ON_STAR --> DIRECT : DirectEvent
            ON_STAR --> ON_STAR : IlsEvent
            ON_STAR --> APPROACH_TRANSITION : IlsEvent
            ON_STAR --> HOLDING : HoldEvent
            ON_STAR --> ON_STAR : Sensed
            ON_STAR --> DEVIATING : DeviationEvent
            VECTORED --> HOLDING : HoldEvent
            VECTORED --> ON_STAR : ResumeStarEvent
            VECTORED --> ON_STAR : StarEvent
            VECTORED --> DEVIATING : DeviationEvent
            VECTORED --> VECTORED : HeadingEvent
            DIRECT --> HOLDING : HoldEvent
            DIRECT --> ON_STAR : ResumeStarEvent
            DIRECT --> ON_STAR : StarEvent
            DIRECT --> DEVIATING : DeviationEvent
            DIRECT --> VECTORED : Sensed
            APPROACH_TRANSITION --> HOLDING : HoldEvent
            APPROACH_TRANSITION --> APPROACH_TRANSITION : Sensed
            APPROACH_TRANSITION --> CLEARED : Sensed
            HOLDING --> HOLDING : HoldEvent
            HOLDING --> ON_STAR : ResumeStarEvent
            HOLDING --> ON_STAR : StarEvent
            DEVIATING --> ON_STAR : ResumeStarEvent
            DEVIATING --> ON_STAR : StarEvent
            DEVIATING --> VECTORED : Sensed
            CLEARED --> HOLDING : HoldEvent
            CLEARED --> ON_STAR : ResumeStarEvent
            CLEARED --> ON_STAR : StarEvent
            CLEARED --> CLEARED : HeadingEvent
        }
        DEPARTING
        ORBITING
        INTERCEPTING
        VISUAL
        ESTABLISHED
        ON_GLIDESLOPE
        HANDED_OFF
        GO_AROUND
        TCAS_RA
        
        [*] --> NAV
        NAV --> NAV : AltitudeEvent
        NAV --> NAV : SpeedEvent
        NAV --> ORBITING : OrbitEvent
        NAV --> VISUAL : VisualEvent
        DEPARTING --> DEPARTING : AltitudeEvent
        DEPARTING --> DEPARTING : SpeedEvent
        ORBITING --> ORBITING : AltitudeEvent
        ORBITING --> ORBITING : SpeedEvent
        ORBITING --> VISUAL : VisualEvent
        ORBITING --> ORBITING : OrbitEvent
        INTERCEPTING --> INTERCEPTING : AltitudeEvent
        INTERCEPTING --> INTERCEPTING : SpeedEvent
        INTERCEPTING --> VISUAL : VisualEvent
        INTERCEPTING --> ESTABLISHED : Sensed
        VISUAL --> VISUAL : SpeedEvent
        VISUAL --> VISUAL : VisualEvent
        VISUAL --> GO_AROUND : GoAroundEvent
        VISUAL --> GO_AROUND : Sensed
        VISUAL --> ON_GLIDESLOPE : Sensed
        ESTABLISHED --> ESTABLISHED : AltitudeEvent
        ESTABLISHED --> ESTABLISHED : SpeedEvent
        ESTABLISHED --> GO_AROUND : GoAroundEvent
        ESTABLISHED --> HANDED_OFF : HandoffEvent
        ESTABLISHED --> GO_AROUND : Sensed
        ESTABLISHED --> ON_GLIDESLOPE : Sensed
        ON_GLIDESLOPE --> ON_GLIDESLOPE : SpeedEvent
        ON_GLIDESLOPE --> GO_AROUND : GoAroundEvent
        ON_GLIDESLOPE --> HANDED_OFF : HandoffEvent
        ON_GLIDESLOPE --> GO_AROUND : Sensed
        HANDED_OFF --> GO_AROUND : Sensed
        HANDED_OFF --> HANDED_OFF : Sensed
        GO_AROUND --> GO_AROUND : AltitudeEvent
        GO_AROUND --> GO_AROUND : SpeedEvent
        GO_AROUND --> VISUAL : VisualEvent
    }
    LANDED
    LEFT_SECTOR
    COLLIDED
    
    [*] --> IN_FLIGHT
    IN_FLIGHT --> COLLIDED : Sensed
    IN_FLIGHT --> LEFT_SECTOR : Sensed
    LANDED --> [*]
    LEFT_SECTOR --> [*]
    COLLIDED --> [*]
}

ON_STAR --> DEPARTING : DepartEvent
CLEARED --> ESTABLISHED : Sensed
CLEARED --> INTERCEPTING : Sensed
NAV --> VECTORED : HeadingEvent
NAV --> DIRECT : DirectEvent
DEPARTING --> VECTORED : HeadingEvent
DEPARTING --> DIRECT : DirectEvent
ORBITING --> VECTORED : HeadingEvent
ORBITING --> DIRECT : DirectEvent
ORBITING --> ON_STAR : ResumeStarEvent
ORBITING --> ON_STAR : StarEvent
ORBITING --> HOLDING : HoldEvent
INTERCEPTING --> CLEARED : HeadingEvent
INTERCEPTING --> DIRECT : DirectEvent
INTERCEPTING --> CLEARED : Sensed
VISUAL --> VECTORED : HeadingEvent
VISUAL --> DIRECT : DirectEvent
ESTABLISHED --> VECTORED : HeadingEvent
ESTABLISHED --> DIRECT : DirectEvent
ON_GLIDESLOPE --> VECTORED : HeadingEvent
ON_GLIDESLOPE --> LANDED : Sensed
HANDED_OFF --> LANDED : Sensed
GO_AROUND --> VECTORED : HeadingEvent
GO_AROUND --> DIRECT : DirectEvent
GO_AROUND --> ON_STAR : ResumeStarEvent
GO_AROUND --> ON_STAR : StarEvent
GO_AROUND --> HOLDING : HoldEvent
IN_FLIGHT --> TCAS_RA : Sensed
```
