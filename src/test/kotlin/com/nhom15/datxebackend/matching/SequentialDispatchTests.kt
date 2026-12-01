package com.nhom15.datxebackend.matching

import com.nhom15.datxebackend.driver.verification.DriverVerificationEligibility
import com.nhom15.datxebackend.common.domain.*
import com.nhom15.datxebackend.common.enums.*
import com.nhom15.datxebackend.common.event.EventPublisher
import com.nhom15.datxebackend.common.exception.ConflictException
import com.nhom15.datxebackend.common.port.NearbyDriverQueryPort
import com.nhom15.datxebackend.common.port.NearbyDriver
import com.nhom15.datxebackend.matching.dto.RankedDriverDTO
import com.nhom15.datxebackend.common.redis.RedisKeys
import com.nhom15.datxebackend.config.properties.MatchingProperties
import com.nhom15.datxebackend.driver.repository.DriverRepository
import com.nhom15.datxebackend.matching.service.*
import com.nhom15.datxebackend.notification.api.NotificationPort
import com.nhom15.datxebackend.notification.api.Recipient
import com.nhom15.datxebackend.notification.dto.RideOfferPayload
import com.nhom15.datxebackend.common.port.RideAssignmentPort
import com.nhom15.datxebackend.ride.entity.*
import com.nhom15.datxebackend.ride.repository.*
import com.nhom15.datxebackend.ride.service.state.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Instant
import java.time.Duration
import java.time.Clock
import com.nhom15.datxebackend.config.properties.ScheduledRideProperties
import java.util.Optional

class SequentialDispatchTests {
    private fun ride(status: RideStatus = RideStatus.SEARCHING, scheduledAt: Instant? = null) = Ride(
        customerId=1, vehicleId=2, type=if (scheduledAt == null) RideType.INSTANT else RideType.SCHEDULED,
        scheduledAt=scheduledAt, pickup=Location(GeoPoint(21.03,105.84),"Đón"),
        dropoff=Location(GeoPoint(21.04,105.85),"Đến"), vehicleType=VehicleType.CAR,
        transmission=Transmission.AUTO, fareEstimate=30000, paymentMethod=PaymentMethod.CASH,
        status=status,
    ).apply { id=42; searchExpiresAt=Instant.now().plusSeconds(90) }

    private fun mockTransactions() = mock(PlatformTransactionManager::class.java).also {
        `when`(it.getTransaction(any())).thenAnswer { SimpleTransactionStatus() }
    }

    private fun dispatchService(
        nearby: NearbyDriverQueryPort, redis: StringRedisTemplate, rides: RideRepository,
        offers: DispatchOfferRepository, publisher: ApplicationEventPublisher, builder: RideOfferBuilder,
        notifications: NotificationPort, clock: Clock,
    ): RideDispatchService {
        val properties = MatchingProperties()
        val state = DispatchStateStore(redis, properties)
        val selection = spy(DriverSelectionService(mock(DriverRepository::class.java), properties,
            verification = mock(DriverVerificationEligibility::class.java), state = state,
            nearbyDriverQueryPort = nearby, offers = offers, rides = rides))
        doAnswer { it.getArgument<() -> Boolean>(2).invoke() }
            .`when`(selection).recordOfferIfEligible(any(Ride::class.java) ?: ride(), anyLong(), any<() -> Boolean>() ?: { false })
        doAnswer { call ->
            call.getArgument<List<NearbyDriver>>(0).map { RankedDriverDTO(it.driverId, it.distanceKm, 1.0) }
        }.`when`(selection).filterAndRankDrivers(anyList(), any(VehicleType::class.java) ?: VehicleType.CAR,
            any(Transmission::class.java) ?: Transmission.AUTO, anyDouble(), any(Ride::class.java))
        val lifecycle = OfferLifecycleService(state, properties, offers, notifications, rides, selection,
            builder, clock, mockTransactions())
        return RideDispatchService(state, selection, properties, publisher, lifecycle, rides,
            mock(RideDispatchOutboxRepository::class.java), ScheduledRideProperties(), clock)
    }

    @Test fun `offer defaults allow twenty-five seconds on the client and preserve the server grace`() {
        val properties = MatchingProperties()
        assertEquals(27L, properties.offerTimeout.seconds)
        assertEquals(25L, properties.offerTimeout.minus(properties.clientOfferGrace).seconds)
    }

    @Test fun `empty scans expand radius then rescan max radius until absolute deadline`() {
        val rides=mock(RideRepository::class.java)
        val redis=mock(StringRedisTemplate::class.java, RETURNS_DEEP_STUBS)
        val nearby=mock(NearbyDriverQueryPort::class.java)
        val publisher=mock(ApplicationEventPublisher::class.java)
        val notifications=mock(NotificationPort::class.java)
        val offers=mock(DispatchOfferRepository::class.java)
        val current=ride()
        `when`(rides.findById(42)).thenReturn(Optional.of(current))
        `when`(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(java.time.Duration::class.java))).thenReturn(true)
        `when`(redis.opsForHash<String,String>().get(RedisKeys.rideState("42"),"status")).thenReturn("SEARCHING")
        `when`(redis.opsForHash<String,String>().get(RedisKeys.rideState("42"),"nextRoundIndex")).thenReturn("0","1","2","3")
        val service = dispatchService(nearby, redis, rides, offers, publisher, mock(RideOfferBuilder::class.java),
            notifications, Clock.systemUTC())
        repeat(4) { assertEquals(java.time.Duration.ofSeconds(3), service.dispatchRide(42)) }
        verify(nearby).findNearbyDrivers(GeoPoint(21.03,105.84),2.0,500L)
        verify(nearby).findNearbyDrivers(GeoPoint(21.03,105.84),3.0,500L)
        verify(nearby,times(2)).findNearbyDrivers(GeoPoint(21.03,105.84),5.0,500L)
        verifyNoInteractions(publisher, notifications)
        current.searchExpiresAt=Instant.now().minusSeconds(1)
        assertNull(service.dispatchRide(42))
        assertEquals(42L, (mockingDetails(publisher).invocations.single().arguments[0] as com.nhom15.datxebackend.ride.event.RideNoDriverFound).rideId)
    }

    @Test fun `scan expands the query for attempted drivers and puts ignored drivers last`() {
        val current = ride()
        val rides = mock(RideRepository::class.java)
        val redis = mock(StringRedisTemplate::class.java, RETURNS_DEEP_STUBS)
        val nearby = mock(NearbyDriverQueryPort::class.java)
        val offers = mock(DispatchOfferRepository::class.java)
        val properties = MatchingProperties()
        val point = current.pickup.geoPoint
        `when`(rides.findById(42)).thenReturn(Optional.of(current))
        `when`(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(Duration::class.java))).thenReturn(true)
        `when`(redis.opsForHash<String, String>().get(RedisKeys.rideState("42"), "status")).thenReturn("SEARCHING")
        `when`(offers.attemptedDrivers(42)).thenReturn(setOf("3"))
        `when`(nearby.findNearbyDrivers(point, 2.0, 501L)).thenReturn(listOf(
            NearbyDriver(3, 0.1, point), NearbyDriver(7, 0.2, point), NearbyDriver(9, 0.4, point)))
        `when`(offers.ignoredCounts(listOf(3L, 7L, 9L), properties.ignoredWindow))
            .thenReturn(mapOf(7L to properties.ignoredThreshold))
        val service = dispatchService(nearby, redis, rides, offers, mock(ApplicationEventPublisher::class.java),
            mock(RideOfferBuilder::class.java), mock(NotificationPort::class.java), Clock.systemUTC())

        service.dispatchRide(42)

        verify(redis).execute(DispatchScripts.COMPLETE_ROUND, listOf(RedisKeys.rideState("42"), RedisKeys.rideCandidates("42")),
            "0", com.nhom15.datxebackend.common.redis.RedisTtl.RIDE_CANDIDATES.seconds.toString(), "9", "7")
    }

    @Test fun `pending offer uses the durable ledger expiry and returns the live offer id`() {
        val rides=mock(RideRepository::class.java)
        val redis=mock(StringRedisTemplate::class.java, RETURNS_DEEP_STUBS)
        val offers=mock(DispatchOfferRepository::class.java)
        val builder=mock(RideOfferBuilder::class.java)
        val current=ride()
        val expires=Instant.now().plusSeconds(12)
        `when`(redis.opsForValue().get(RedisKeys.driverLock("7"))).thenReturn("42")
        `when`(redis.opsForHash<String,String>().entries(RedisKeys.rideState("42"))).thenReturn(
            mapOf("status" to "SEARCHING", "currentDriver" to "7", "currentOfferId" to "offer-1"))
        `when`(offers.outstanding(42)).thenReturn(DispatchOffer("offer-1", 42, 7, expires))
        `when`(rides.findById(42)).thenReturn(Optional.of(current))
        val payload=mock(RideOfferPayload::class.java)
        `when`(builder.build(42, 7, expires.toEpochMilli(), "offer-1")).thenReturn(payload)
        val service=RideAcceptanceService(redis, mock(RideAssignmentPort::class.java), rides,
            mock(RideDispatchService::class.java), mock(OfferLifecycleService::class.java), builder,
            MatchingProperties(), offers, mockTransactions())
        assertSame(payload, service.pendingOffer(7))
    }

    @Test fun `scheduled searches slow down at max radius and stop at 08 10`() {
        val rides = mock(RideRepository::class.java)
        val redis = mock(StringRedisTemplate::class.java, RETURNS_DEEP_STUBS)
        val nearby = mock(NearbyDriverQueryPort::class.java)
        val publisher = mock(ApplicationEventPublisher::class.java)
        val notifications = mock(NotificationPort::class.java)
        val builder = mock(RideOfferBuilder::class.java)
        val offers = mock(DispatchOfferRepository::class.java) { invocation ->
            if (invocation.method.name == "record") true else RETURNS_DEFAULTS.answer(invocation)
        }
        val pickup = Instant.parse("2026-11-09T01:00:00Z")
        val cutoff = pickup.plusSeconds(600)
        val clock = mock(Clock::class.java)
        val scheduledRide = ride(scheduledAt = pickup).apply { searchExpiresAt = cutoff }
        `when`(rides.findById(42)).thenReturn(Optional.of(scheduledRide))
        `when`(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(Duration::class.java))).thenReturn(true)
        `when`(redis.opsForHash<String,String>().get(RedisKeys.rideState("42"), "status")).thenReturn("SEARCHING")
        `when`(redis.opsForHash<String,String>().get(RedisKeys.rideState("42"), "nextRoundIndex")).thenReturn("0", "1", "2", "3")
        val service = dispatchService(nearby, redis, rides, offers, publisher, builder, notifications, clock)

        `when`(clock.instant()).thenReturn(pickup.minusSeconds(900))
        assertEquals(Duration.ofSeconds(3), service.dispatchRide(42))
        assertEquals(Duration.ofSeconds(3), service.dispatchRide(42))
        assertEquals(Duration.ofSeconds(15), service.dispatchRide(42))

        `when`(clock.instant()).thenReturn(pickup.plusSeconds(60))
        assertEquals(Duration.ofSeconds(15), service.dispatchRide(42))
        verify(nearby).findNearbyDrivers(GeoPoint(21.03,105.84), 2.0, 500L)
        verify(nearby).findNearbyDrivers(GeoPoint(21.03,105.84), 3.0, 500L)
        verifyNoInteractions(publisher)

        val lateDriver = listOf(NearbyDriver(7, 4.0, GeoPoint(21.06, 105.86)))
        `when`(clock.instant()).thenReturn(pickup.plusSeconds(75))
        `when`(nearby.findNearbyDrivers(GeoPoint(21.03,105.84), 5.0, 500L)).thenReturn(lateDriver)
        `when`(redis.execute(eq(DispatchScripts.OFFER_NEXT), anyList(), anyString(), anyString(), anyString(),
            anyString(), anyString(), anyString())).thenReturn("7")
        val payload = mock(RideOfferPayload::class.java)
        `when`(builder.build(eq(42L), eq(7L), eq(pickup.plusSeconds(102).toEpochMilli()), anyString())).thenReturn(payload)
        assertEquals(Duration.ofSeconds(28), service.dispatchRide(42))
        verify(notifications).send(Recipient.Driver(7), payload)
        verify(nearby, times(3)).findNearbyDrivers(GeoPoint(21.03,105.84), 5.0, 500L)

        `when`(clock.instant()).thenReturn(cutoff.minusSeconds(9))
        assertEquals(Duration.ofSeconds(9), service.dispatchRide(42))
        verifyNoMoreInteractions(nearby)

        `when`(clock.instant()).thenReturn(cutoff)
        assertNull(service.dispatchRide(42))
        assertEquals(42L, (mockingDetails(publisher).invocations.single().arguments[0] as com.nhom15.datxebackend.ride.event.RideNoDriverFound).rideId)
        verifyNoMoreInteractions(notifications)
    }

    @Test fun `scheduled search and redispatch share the original pickup deadline`() {
        val rides = mock(RideRepository::class.java)
        val outbox = mock(RideDispatchOutboxRepository::class.java)
        val pickup = Instant.now().plusSeconds(15 * 60)
        val current = ride(RideStatus.PENDING, pickup)
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        `when`(rides.compareAndSetStatus(eq(42L), anyString(), anyString(), anyLong())).thenReturn(1)
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), outbox)

        service.transition(RideTransitionCommand(42, RideTransitionEvent.START_SEARCH, SYSTEM_RIDE_ACTOR))
        assertEquals(pickup.plus(Duration.ofMinutes(10)), current.searchExpiresAt)
        assertThrows(ConflictException::class.java) {
            service.transition(RideTransitionCommand(42, RideTransitionEvent.NO_DRIVER_FOUND, SYSTEM_RIDE_ACTOR))
        }

        current.status = RideStatus.DRIVER_ASSIGNED
        current.driverId = 7
        service.transition(RideTransitionCommand(42, RideTransitionEvent.CANCEL, driverRideActor(7), cancelReason = "Không thể đón"))
        assertEquals(RideStatus.SEARCHING, current.status)
        assertEquals(pickup.plus(Duration.ofMinutes(10)), current.searchExpiresAt)
        verify(outbox, times(2)).schedule(42)
    }

    @Test fun `driver cancellation after a scheduled deadline cannot restart search`() {
        val rides = mock(RideRepository::class.java)
        val outbox = mock(RideDispatchOutboxRepository::class.java)
        val current = ride(RideStatus.DRIVER_ASSIGNED, Instant.now().minusSeconds(11 * 60)).apply { driverId = 7 }
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        `when`(rides.compareAndSetStatus(eq(42L), anyString(), anyString(), anyLong())).thenReturn(1)
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), outbox)

        service.transition(RideTransitionCommand(42, RideTransitionEvent.CANCEL, driverRideActor(7), cancelReason = "Không thể đón"))
        assertEquals(RideStatus.NO_DRIVER_FOUND, current.status)
        verifyNoInteractions(outbox)
    }

    @Test fun `an offer still renders when pickup GPS is unavailable`() {
        val rides = mock(RideRepository::class.java)
        val redis = mock(StringRedisTemplate::class.java, RETURNS_DEEP_STUBS)
        val customers = mock(com.nhom15.datxebackend.customer.repository.CustomerRepository::class.java)
        val pickup = Instant.parse("2026-11-09T01:00:00Z")
        `when`(rides.findById(42)).thenReturn(Optional.of(ride(scheduledAt = pickup)))
        `when`(redis.opsForHash<String, String>().entries(RedisKeys.driverLocation("7"))).thenReturn(emptyMap())
        `when`(redis.opsForGeo().position(RedisKeys.GEO_KEY, "7")).thenReturn(listOf(null))
        val offer = RideOfferBuilder(rides, redis, customers, MatchingProperties())
            .build(42, 7, Instant.now().plusSeconds(25).toEpochMilli(), "offer-1")
        assertEquals("offer-1", offer.offerId)
        assertNull(offer.distanceToPickupKm)
        assertNull(offer.etaToPickupMin)
        assertEquals("Đón", offer.pickup.address)
        assertTrue(offer.driverEarning > 0)
        assertEquals(pickup, offer.scheduledAt)
        val mapper = tools.jackson.module.kotlin.jacksonObjectMapper()
        assertEquals(pickup.toString(), mapper.readTree(mapper.writeValueAsString(offer)).path("scheduledAt").stringValue())
    }

    @Test fun `outstanding offer wakes the tick at expiry plus grace`() {
        val rides=mock(RideRepository::class.java)
        val redis=mock(StringRedisTemplate::class.java, RETURNS_DEEP_STUBS)
        val nearby=mock(NearbyDriverQueryPort::class.java)
        val offers=mock(DispatchOfferRepository::class.java)
        val current=ride()
        `when`(rides.findById(42)).thenReturn(Optional.of(current))
        `when`(redis.opsForValue().setIfAbsent(anyString(), anyString(), any(java.time.Duration::class.java))).thenReturn(true)
        `when`(redis.opsForHash<String,String>().get(RedisKeys.rideState("42"),"status")).thenReturn("SEARCHING")
        `when`(offers.outstanding(42)).thenReturn(DispatchOffer("offer-1",42,7,Instant.now().plusSeconds(10)))
        val service = dispatchService(nearby, redis, rides, offers, mock(ApplicationEventPublisher::class.java),
            mock(RideOfferBuilder::class.java), mock(NotificationPort::class.java), Clock.systemUTC())
        val delay=service.dispatchRide(42)
        assertNotNull(delay)
        assertTrue(delay!! >= java.time.Duration.ofSeconds(10) && delay <= java.time.Duration.ofSeconds(12))
    }

    @Test fun `stale offer token and generation never reserve and only the accepted token can replay`() {
        val rides = mock(RideRepository::class.java)
        val redis = mock(StringRedisTemplate::class.java)
        val offers = mock(DispatchOfferRepository::class.java)
        val service = RideAcceptanceService(redis, mock(RideAssignmentPort::class.java), rides,
            mock(RideDispatchService::class.java), mock(OfferLifecycleService::class.java),
            mock(RideOfferBuilder::class.java), MatchingProperties(), offers, mockTransactions())
        val trip = ride()
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(trip))
        val offer = DispatchOffer("current", 42, 7, Instant.now().plusSeconds(10), 0)
        `when`(offers.outstanding(42)).thenReturn(offer)
        assertFalse(service.accept(42, 7, "stale"))
        trip.redispatchCount = 1
        assertFalse(service.accept(42, 7, "current"))
        trip.status = RideStatus.DRIVER_ASSIGNED
        trip.driverId = 7
        `when`(offers.accepted("accepted", 42, 7, 1)).thenReturn(true)
        assertFalse(service.accept(42, 7, "stale"))
        assertTrue(service.accept(42, 7, "accepted"))
        verifyNoInteractions(redis)
    }

    @Test fun `conditional status race loser produces no side effects`() {
        val rides=mock(RideRepository::class.java)
        val history=mock(RideStatusHistoryRepository::class.java)
        val events=mock(EventPublisher::class.java)
        val outbox=mock(RideDispatchOutboxRepository::class.java)
        val current=ride().apply { searchExpiresAt=Instant.now().minusSeconds(1) }
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        val service=machine(rides,history,events,outbox)
        assertThrows(ConflictException::class.java) { service.transition(RideTransitionCommand(42,RideTransitionEvent.NO_DRIVER_FOUND,SYSTEM_RIDE_ACTOR)) }
        assertEquals(RideStatus.SEARCHING,current.status)
        verifyNoInteractions(history,events,outbox)
    }

    @Test fun `customer can cancel a search without a reason`() {
        val rides = mock(RideRepository::class.java)
        val current = ride()
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        `when`(rides.compareAndSetStatus(42L, "SEARCHING", "CANCELLED", current.version)).thenReturn(1)
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), mock(RideDispatchOutboxRepository::class.java))

        val cancelled = service.transition(RideTransitionCommand(42, RideTransitionEvent.CANCEL, customerRideActor(1)))

        assertEquals(RideStatus.CANCELLED, cancelled.status)
        assertNull(cancelled.cancelReason)
        assertEquals(1L, cancelled.cancelledBy)
    }

    @Test fun `customer cancellation without a reason loses when a driver has already been assigned`() {
        val rides = mock(RideRepository::class.java)
        val current = ride(RideStatus.DRIVER_ASSIGNED).apply { driverId = 7 }
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), mock(RideDispatchOutboxRepository::class.java))

        assertThrows(ConflictException::class.java) {
            service.transition(RideTransitionCommand(42, RideTransitionEvent.CANCEL, customerRideActor(1)))
        }

        verify(rides, never()).compareAndSetStatus(anyLong(), anyString(), anyString(), anyLong())
        assertEquals(RideStatus.DRIVER_ASSIGNED, current.status)
    }

    @Test fun `driver cancellation redispatches twice then ends without a third search`() {
        val rides=mock(RideRepository::class.java)
        val history=mock(RideStatusHistoryRepository::class.java)
        val events=mock(EventPublisher::class.java)
        val outbox=mock(RideDispatchOutboxRepository::class.java)
        val current=ride(RideStatus.DRIVER_ASSIGNED).apply { driverId=7 }
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        `when`(rides.compareAndSetStatus(eq(42L),anyString(),anyString(),anyLong())).thenReturn(1)
        val service=machine(rides,history,events,outbox)
        for (i in 0..2) {
            val driverId=7L+i
            current.status=RideStatus.DRIVER_ASSIGNED;current.driverId=driverId
            service.transition(RideTransitionCommand(42,RideTransitionEvent.CANCEL,driverRideActor(driverId),cancelReason="Không thể đón"))
            if(i<2) {
                assertEquals(RideStatus.SEARCHING,current.status);assertNull(current.driverId)
                assertEquals("Không thể đón",current.lastRedispatchReason)
                assertEquals(driverId,current.lastRedispatchDriverId)
                assertNotNull(current.lastRedispatchAt)
            }
            else assertEquals(RideStatus.NO_DRIVER_FOUND,current.status)
        }
        assertEquals(2,current.redispatchCount)
        verify(outbox,times(2)).schedule(42)
    }

    @Test fun `old search timeout and old generation cannot end a new redispatch`() {
        val rides = mock(RideRepository::class.java)
        val current = ride().apply { redispatchCount = 1 }
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), mock(RideDispatchOutboxRepository::class.java))
        assertThrows(ConflictException::class.java) { service.transition(RideTransitionCommand(42, RideTransitionEvent.NO_DRIVER_FOUND, SYSTEM_RIDE_ACTOR)) }
        assertThrows(ConflictException::class.java) { service.transition(RideTransitionCommand(42, RideTransitionEvent.SYSTEM_FAILURE, SYSTEM_RIDE_ACTOR, expectedSearchGeneration = 0)) }
        assertEquals(RideStatus.SEARCHING, current.status)
    }

    @Test fun `completion rejects cancelled completed and pre-handover rides without publishing payment`() {
        for (status in listOf(RideStatus.CANCELLED, RideStatus.COMPLETED, RideStatus.IN_PROGRESS)) {
            val rides = mock(RideRepository::class.java)
            val current = ride(status).apply { driverId = 7 }
            `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
            val events = mock(EventPublisher::class.java)
            val service = machine(rides, mock(RideStatusHistoryRepository::class.java), events, mock(RideDispatchOutboxRepository::class.java))
            assertThrows(com.nhom15.datxebackend.payment.exception.InvalidTripStateException::class.java) {
                service.transition(RideTransitionCommand(42, RideTransitionEvent.COMPLETE, driverRideActor(7)))
            }
            verifyNoInteractions(events)
        }
    }

    @Test fun `cancelled ride releases its voucher for reuse`() {
        val rides = mock(RideRepository::class.java)
        val current = ride()
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        `when`(rides.compareAndSetStatus(42L, "SEARCHING", "CANCELLED", current.version)).thenReturn(1)
        val vouchers = mock(com.nhom15.datxebackend.voucher.service.VoucherService::class.java)
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), mock(RideDispatchOutboxRepository::class.java), vouchers)

        service.transition(RideTransitionCommand(42, RideTransitionEvent.CANCEL, customerRideActor(1)))

        verify(vouchers).releaseForRide(42)
    }

    @Test fun `driver redispatch keeps the voucher while the ride searches again`() {
        val rides = mock(RideRepository::class.java)
        val current = ride(RideStatus.DRIVER_ASSIGNED).apply { driverId = 7 }
        `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
        `when`(rides.compareAndSetStatus(eq(42L), anyString(), anyString(), anyLong())).thenReturn(1)
        val vouchers = mock(com.nhom15.datxebackend.voucher.service.VoucherService::class.java)
        val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java), mock(RideDispatchOutboxRepository::class.java), vouchers)

        service.transition(RideTransitionCommand(42, RideTransitionEvent.CANCEL, driverRideActor(7), cancelReason = "Không thể đón"))

        verify(vouchers, never()).releaseForRide(anyLong())
    }

    @Test fun `customer cancellation driver cancellation and completion all invalidate the released driver after commit`() {
        val scenarios = listOf(
            Triple(RideStatus.DRIVER_ASSIGNED, RideTransitionEvent.CANCEL, customerRideActor(1)),
            Triple(RideStatus.DRIVER_ASSIGNED, RideTransitionEvent.CANCEL, driverRideActor(7)),
            Triple(RideStatus.VEHICLE_RETURNED, RideTransitionEvent.COMPLETE, driverRideActor(7)),
        )
        for ((status, event, actor) in scenarios) {
            val rides = mock(RideRepository::class.java)
            val drivers = mock(DriverRepository::class.java)
            val reports = mock(VehicleHandoverReportRepository::class.java)
            val cache = com.nhom15.datxebackend.auth.security.AuthenticatedUserCache(60_000)
            val current = ride(status).apply { driverId = 7 }
            val driver = com.nhom15.datxebackend.driver.entity.Driver().apply {
                firebaseUid = "driver7"
                this.status = DriverStatus.BUSY
            }
            fun readStatus() = cache.get(driver.firebaseUid, Role.DRIVER) {
                com.nhom15.datxebackend.common.security.AuthUser(7, driver.firebaseUid, Role.DRIVER, null, null, null, driver.status.name)
            }?.status
            `when`(rides.findByIdForUpdate(42)).thenReturn(Optional.of(current))
            `when`(rides.compareAndSetStatus(eq(42L), anyString(), anyString(), anyLong())).thenReturn(1)
            `when`(drivers.findByIdForUpdate(7)).thenReturn(Optional.of(driver))
            `when`(reports.findByRideIdAndPhase(42, HandoverPhase.DROPOFF)).thenReturn(
                VehicleHandoverReport(current, HandoverPhase.DROPOFF, 1200, confirmedByCustomer = true),
            )
            val service = machine(rides, mock(RideStatusHistoryRepository::class.java), mock(EventPublisher::class.java),
                mock(RideDispatchOutboxRepository::class.java), drivers = drivers, reports = reports, cache = cache)
            TransactionSynchronizationManager.initSynchronization()
            try {
                assertEquals("BUSY", readStatus())
                service.transition(RideTransitionCommand(42, event, actor, cancelReason = "Test"))
                assertEquals(DriverStatus.ONLINE, driver.status)
                assertEquals("BUSY", readStatus())
                TransactionSynchronizationManager.getSynchronizations().single().afterCommit()
                assertEquals("ONLINE", readStatus())
            } finally {
                TransactionSynchronizationManager.clearSynchronization()
            }
        }
    }

    private fun machine(rides: RideRepository,history: RideStatusHistoryRepository,events: EventPublisher,outbox: RideDispatchOutboxRepository,
                        vouchers: com.nhom15.datxebackend.voucher.service.VoucherService = mock(com.nhom15.datxebackend.voucher.service.VoucherService::class.java),
                        drivers: DriverRepository = mock(DriverRepository::class.java),
                        reports: VehicleHandoverReportRepository = mock(VehicleHandoverReportRepository::class.java),
                        cache: com.nhom15.datxebackend.auth.security.AuthenticatedUserCache? = null) =
        RideStateMachine(rides,history,events,reports,
            mock(com.nhom15.datxebackend.chat.service.ConversationService::class.java),MatchingProperties(),outbox,
            mock(DispatchOfferRepository::class.java),drivers,
            mock(com.nhom15.datxebackend.payment.service.WalletService::class.java), vouchers,
            ScheduledRideProperties(),Clock.systemUTC(), verification = mock(DriverVerificationEligibility::class.java) {
                if (it.method.name == "statusAfterRide") DriverStatus.ONLINE else org.mockito.Mockito.RETURNS_DEFAULTS.answer(it)
            }, userCache = cache)
}
