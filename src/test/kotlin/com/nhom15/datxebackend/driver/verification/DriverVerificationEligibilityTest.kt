package com.nhom15.datxebackend.driver.verification

import com.nhom15.datxebackend.common.enums.Transmission
import com.nhom15.datxebackend.common.enums.VehicleType
import com.nhom15.datxebackend.driver.entity.Driver
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriverVerificationEligibilityTest {
    private val projection = mock(VerificationProjectionRepository::class.java)
    private val service = DriverVerificationEligibility(projection)
    private val driver = Driver().apply { id = 7; firebaseUid = "synthetic-driver"; verificationStatus = "APPROVED" }

    private fun motorcycleRecord(): DriverVerificationProjection {
        val entitlement = LicenseEntitlement("A", LicenseValidity.NO_EXPIRY, null)
        val groups = supportedCapabilityGroups.filter { it.vehicleType == VehicleType.MOTORCYCLE }
        return DriverVerificationProjection(
            VerificationStatus.APPROVED, listOf(entitlement),
            revision = 4,
            capabilities = groups.map {
                ApprovedCapability(it.id, UUID.randomUUID(), 3, 4, LicenseEligibilityPolicy.VERSION, listOf(entitlement))
            },
            enabledGroups = groups.mapTo(mutableSetOf()) { it.id },
        )
    }

    @Test
    fun `explicit no expiry authorizes only the relevant approved class`() {
        `when`(projection.current(driver.firebaseUid)).thenReturn(motorcycleRecord())
        assertTrue(service.mayDrive(driver, VehicleType.MOTORCYCLE, Transmission.AUTO))
        assertTrue(service.mayDrive(driver, VehicleType.MOTORCYCLE, Transmission.MANUAL))
        assertFalse(service.mayDrive(driver, VehicleType.CAR, Transmission.MANUAL))
    }

    @Test
    fun `an approved driver loses eligibility after the confirmed CCCD expiry`() {
        val today = capabilityToday()
        val record = motorcycleRecord()
        `when`(projection.current(driver.firebaseUid)).thenReturn(record.copy(cccdExpiresOn = today))
        assertTrue(service.mayDrive(driver, VehicleType.MOTORCYCLE, Transmission.AUTO))
        `when`(projection.current(driver.firebaseUid)).thenReturn(record.copy(cccdExpiresOn = today.minusDays(1)))
        assertFalse(service.mayDrive(driver, VehicleType.MOTORCYCLE, Transmission.AUTO))
    }

    @Test
    fun `unknown expiry and revoked pending or missing projections never inherit legacy approval`() {
        assertFalse(service.mayDrive(driver, VehicleType.MOTORCYCLE, Transmission.AUTO))
        for (status in listOf(
            VerificationStatus.APPROVED,
            VerificationStatus.REVOKED,
            VerificationStatus.REJECTED,
            VerificationStatus.NEEDS_MORE_INFO,
        )) {
            `when`(projection.current(driver.firebaseUid)).thenReturn(
                DriverVerificationProjection(status, listOf(LicenseEntitlement("A1", LicenseValidity.UNKNOWN, null))),
            )
            assertFalse(service.mayDrive(driver, VehicleType.MOTORCYCLE, Transmission.AUTO))
        }
    }

    @Test
    fun `unlimited expiry license allows null licenseExpiryDate and native postgres projection controls online access`() {
        assertFalse(service.mayGoOnline(driver, VehicleType.MOTORCYCLE))
        `when`(projection.current(driver.firebaseUid)).thenReturn(motorcycleRecord())
        assertTrue(service.mayGoOnline(driver, VehicleType.MOTORCYCLE))
    }
}
