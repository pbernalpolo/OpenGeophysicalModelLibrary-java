package geophysicalModelLibrary.magnetic;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import numericalLibrary.types.Vector3;



/**
 * Implements test methods for {@link AsynchronousWorldMagneticModel}.
 * <p>
 * The decorated model is a {@link ControllableModel}.
 * It is a real {@link WorldMagneticModel}, loaded from a synthetic two-degree {@code .COF}, whose evaluation is
 * replaced by something cheap, counted, and controllable.
 * That makes observable both what the decorator decides and when it decides it.
 */
public class AsynchronousWorldMagneticModelTest
{
	////////////////////////////////////////////////////////////////
	/// PRIVATE CONSTANTS
	////////////////////////////////////////////////////////////////

	/**
	 * Position the tests start from, in the Earth-fixed Cartesian frame. [m]
	 */
	private static final Vector3 INITIAL_POSITION = Vector3.fromComponents( 4.0e6 , 1.0e5 , 4.8e6 );

	/**
	 * Minimum distance between evaluations used by the tests. [m]
	 */
	private static final double MINIMUM_DISTANCE_BETWEEN_EVALUATIONS = 1000.0;

	/**
	 * How long a test waits for a background evaluation before giving up. [ms]
	 */
	private static final long TIMEOUT_MILLISECONDS = 10000L;

	/**
	 * Minimal {@code .COF} content, enough for {@link WorldMagneticModel} to load.
	 */
	private static final String SYNTHETIC_COF =
			"    2025.0            SYNTHETIC     01/01/2025\n" +
			"  1  0  -29351.8       0.0       12.0        0.0\n" +
			"  1  1   -1410.8    4545.4        9.7      -21.5\n" +
			"  2  0   -2556.6       0.0      -11.6        0.0\n" +
			"  2  1    2951.1   -3133.6       -5.2      -14.1\n" +
			"  2  2    1649.3    -815.1       -8.0      -12.7\n" +
			"999999999999999999999999999999999999999999999999\n";



	////////////////////////////////////////////////////////////////
	/// TEST METHODS
	////////////////////////////////////////////////////////////////

	/**
	 * Tests that the first position is evaluated before the call returns, so that the getter that follows it answers
	 * exactly as the decorated model's would.
	 */
	@Test
	void theFirstPositionIsEvaluatedBeforeReturning() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			assertEquals( 1 , model.callCount.get() , "The first position must be evaluated." );
			assertEquals( expectedField( INITIAL_POSITION ).x() , cache.getMagneticField().x() , 0.0 ,
					"The getter must answer for the first position right away." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that reading the field before any position has been evaluated fails loudly instead of inventing one.
	 */
	@Test
	void theFieldBeforeAnyPositionFails() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		assertThrows( IllegalStateException.class , () -> cache.getMagneticField() , "Magnetic field." );
		cache.stop();
	}


	/**
	 * Tests that positions inside the minimum distance are answered from what is stored.
	 * Leaving it must evaluate again.
	 */
	@Test
	void evaluationHappensOnlyBeyondTheMinimumDistance() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );

		for( double distance=0.0; distance<MINIMUM_DISTANCE_BETWEEN_EVALUATIONS; distance+=50.0 ) {
			cache.setPosition( shifted( INITIAL_POSITION , distance ) );
		}
		assertEquals( 1 , model.callCount.get() ,
				"No position inside the minimum distance may evaluate the model." );
		assertEquals( expectedField( INITIAL_POSITION ).x() , cache.getMagneticField().x() , 0.0 ,
				"The stored field must still be the one of the evaluated point." );

		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitCallCount( model , 2 );
		awaitField( cache , expectedField( far ) );
		cache.stop();
	}


	/**
	 * Tests that the minimum distance between evaluations can be changed while the model is in use.
	 * The new value must take effect immediately.
	 */
	@Test
	void theMinimumDistanceCanBeChangedWhileInUse() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );
		assertEquals( MINIMUM_DISTANCE_BETWEEN_EVALUATIONS , cache.minimumDistanceBetweenEvaluations() , 0.0 ,
				"Configured distance." );

		cache.setPosition( shifted( INITIAL_POSITION , 100.0 ) );
		assertEquals( 1 , model.callCount.get() , "100 m is inside the configured 1000 m." );

		cache.setMinimumDistanceBetweenEvaluations( 10.0 );
		cache.setPosition( shifted( INITIAL_POSITION , 100.0 ) );
		awaitCallCount( model , 2 );

		cache.setMaximumDistanceBetweenEvaluations( 1.0e6 );
		cache.setMinimumDistanceBetweenEvaluations( 1.0e5 );
		cache.setPosition( shifted( INITIAL_POSITION , 5.0e4 ) );
		Thread.sleep( 50L );
		assertEquals( 2 , model.callCount.get() , "50 km is inside a 100 km distance." );
		cache.stop();
	}


	/**
	 * Tests that a jump is evaluated before the call returns, so that the getter never answer for a distant point.
	 */
	@Test
	void aJumpIsEvaluatedBeforeReturning() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			Vector3 jumped = shifted( INITIAL_POSITION , 2.0 * cache.maximumDistanceBetweenEvaluations() );
			cache.setPosition( jumped );
			assertEquals( 2 , model.callCount.get() , "The jump must be evaluated." );
			assertEquals( expectedField( jumped ).x() , cache.getMagneticField().x() , 0.0 ,
					"The getter must answer for the jump right away." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that every jump prints a warning, and that a position beyond the minimum distance but not a jump does not.
	 */
	@Test
	void everyJumpPrintsAWarning() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		ByteArrayOutputStream printed = new ByteArrayOutputStream();
		PrintStream standardOutput = System.out;
		try {
			cache.setPosition( INITIAL_POSITION );
			System.setOut( new PrintStream( printed , true , "UTF-8" ) );
			cache.setPosition( shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS ) );
			cache.setPosition( shifted( INITIAL_POSITION , 2.0 * cache.maximumDistanceBetweenEvaluations() ) );
			cache.setPosition( INITIAL_POSITION );
		} finally {
			System.setOut( standardOutput );
			cache.stop();
		}
		assertEquals( 2 , occurrencesOf( "Warning: AsynchronousWorldMagneticModel:" , printed.toString( "UTF-8" ) ) ,
				"Every jump, there and back, must print a warning, and nothing else may." );
	}


	/**
	 * Tests that an evaluation under way when a jump arrives is not published over the jump.
	 * <p>
	 * The jump waits for that evaluation to finish, and is published after it.
	 * The recompute thread must then leave the jump in place, rather than evaluate anything older over it.
	 */
	@Test
	void aJumpIsNotOverwrittenByAnEvaluationUnderWay() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			// Hold the recompute thread inside the model, with a point that is not a jump.
			model.blockOn = new CountDownLatch( 1 );
			cache.setPosition( shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS ) );
			awaitCallCount( model , 2 );

			// The jump has to wait for the evaluation under way, so it is set from a thread of its own.
			Vector3 jumped = shifted( INITIAL_POSITION , 2.0 * cache.maximumDistanceBetweenEvaluations() );
			Thread jumper = new Thread( () -> cache.setPosition( jumped ) );
			jumper.setDaemon( true );
			jumper.start();
			Thread.sleep( 50L );
			model.blockOn.countDown();
			jumper.join( TIMEOUT_MILLISECONDS );

			assertEquals( expectedField( jumped ).x() , cache.getMagneticField().x() , 0.0 ,
					"The jump must be published after the evaluation under way." );
			Thread.sleep( 100L );
			assertEquals( 3 , model.callCount.get() , "Nothing may be evaluated after the jump." );
			assertEquals( expectedField( jumped ).x() , cache.getMagneticField().x() , 0.0 ,
					"Nothing may be published over the jump." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that the maximum distance between evaluations can be changed while the model is in use.
	 * The new value must take effect immediately.
	 */
	@Test
	void theMaximumDistanceCanBeChangedWhileInUse() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			cache.setMaximumDistanceBetweenEvaluations( 2.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			assertEquals( 2.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS , cache.maximumDistanceBetweenEvaluations() , 0.0 ,
					"Configured distance." );

			Vector3 jumped = shifted( INITIAL_POSITION , 3.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( jumped );
			assertEquals( 2 , model.callCount.get() , "3000 m is beyond the configured 2000 m." );
			assertEquals( expectedField( jumped ).x() , cache.getMagneticField().x() , 0.0 ,
					"A jump must be evaluated before returning." );
		} finally {
			cache.stop();
		}
	}

	/**
	 * Tests that the field handed out is not the instance the decorated model reuses.
	 * <p>
	 * {@link WorldMagneticModel#getMagneticField()} returns the same instance on every call, and overwrites its
	 * components on every evaluation.
	 * Passing that instance on would make every vector already handed out change silently at the next evaluation.
	 * A reader looking at it while an evaluation runs could also see components belonging to two different points.
	 */
	@Test
	void theFieldIsCopiedOutOfTheReusedInstance() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );

		Vector3 first = cache.getMagneticField();
		assertNotSame( model.getMagneticField() , first ,
				"The decorator must not hand out the instance the decorated model reuses." );
		double firstX = first.x();

		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitField( cache , expectedField( far ) );
		assertEquals( firstX , first.x() , 0.0 ,
				"A vector already handed out must not change when a later evaluation completes." );
		assertNotSame( first , cache.getMagneticField() , "A new evaluation must publish a new vector." );
		cache.stop();
	}


	/**
	 * Tests that the caller may reuse the vector it passes to the first call, which evaluates immediately.
	 */
	@Test
	void callerMayReuseThePositionVector() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );

		Vector3 position = INITIAL_POSITION.copy();
		cache.setPosition( position );
		double expected = expectedField( INITIAL_POSITION ).x();
		position.setX( position.x() + 1.0e6 );
		assertEquals( expected , cache.getMagneticField().x() , 0.0 ,
				"setPosition must not keep a reference to the caller's vector." );
		cache.stop();
	}


	/**
	 * Tests that the vector handed to a background evaluation is copied too.
	 * <p>
	 * The first call copies on its way into an evaluation that happens immediately.
	 * This one covers the other path, where the vector is left in the request slot and read later, by another thread.
	 * Blocking the model until the caller has overwritten its vector makes the difference deterministic, rather than a
	 * matter of timing.
	 */
	@Test
	void aPositionHandedToTheBackgroundIsCopiedToo() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			Vector3 expected = expectedField( far );
			model.blockOn = new CountDownLatch( 1 );
			cache.setPosition( far );
			far.setX( far.x() + 1.0e6 );
			model.blockOn.countDown();

			awaitField( cache , expected );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that, once the first evaluation is done, a background evaluation never makes the caller wait.
	 */
	@Test
	void aBackgroundEvaluationDoesNotBlockTheCaller() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			double stored = cache.getMagneticField().x();

			model.blockOn = new CountDownLatch( 1 );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			assertEquals( stored , cache.getMagneticField().x() , 0.0 ,
					"A caller must not wait for a background evaluation." );

			model.blockOn.countDown();
			awaitField( cache , expectedField( far ) );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that a point handed over while an evaluation was running is dropped if the evaluation that finished already
	 * covers it.
	 */
	@Test
	void aPointAlreadyCoveredByTheFinishedEvaluationIsDropped() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			model.blockOn = new CountDownLatch( 1 );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			awaitCallCount( model , 2 );

			Vector3 barelyFurther = shifted( INITIAL_POSITION , 2.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( barelyFurther );
			model.blockOn.countDown();

			awaitField( cache , expectedField( far ) );
			Thread.sleep( 100L );
			assertEquals( 2 , model.callCount.get() , "The superseded point must not cost a third evaluation." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that the recompute thread goes idle once it has caught up.
	 * <p>
	 * Two things could go wrong, and only one of them shows up in the evaluation count.
	 * The thread could re-evaluate a point it has already done, which the count catches.
	 * It could also spin without evaluating anything, which the count cannot see at all:
	 * the field would stay correct while a processor burned continuously behind the caller's back.
	 * The thread's own processor time is therefore what is measured here.
	 */
	@Test
	void theRecomputeThreadGoesIdleWhenThereIsNothingToDo() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			awaitField( cache , expectedField( far ) );

			int settled = model.callCount.get();
			long idleMilliseconds = 100L;
			long cpuBefore = recomputeThreadCpuNanos();
			Thread.sleep( idleMilliseconds );
			long cpuAfter = recomputeThreadCpuNanos();

			assertEquals( settled , model.callCount.get() ,
					"With no new position set, the recompute thread must not evaluate anything further." );
			assumeTrue( cpuBefore >= 0L  &&  cpuAfter >= 0L , "Per-thread processor time is not measurable here." );
			long usedMilliseconds = ( cpuAfter - cpuBefore ) / 1000000L;
			assertTrue( usedMilliseconds < idleMilliseconds / 10L ,
					"An idle recompute thread must not burn a processor: it used " + usedMilliseconds + " ms of "
							+ idleMilliseconds + " ms." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that requests do not accumulate, and that the last position set is still the one evaluated.
	 */
	@Test
	void requestsCollapseAndTheLastPositionIsAlwaysEvaluated() throws IOException , InterruptedException
	{
		int callCount = 2000;
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			model.workMilliseconds = 1L;
			// The positions run far ahead of the slow evaluations on purpose. That is not a jump, so none may be taken
			// for one.
			cache.setMaximumDistanceBetweenEvaluations( 1.0e9 );

			Vector3 position = INITIAL_POSITION;
			for( int i=1; i<=callCount; i++ ) {
				position = shifted( INITIAL_POSITION , 1.1 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS * i );
				cache.setPosition( position );
			}

			awaitField( cache , expectedField( position ) );
			assertTrue( model.callCount.get() < callCount / 10 ,
					"Requests must collapse instead of queueing: " + model.callCount.get() + " evaluations for "
							+ callCount + " requests." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that the origin is rejected exactly as the decorated model rejects it, and thrown at the thread that passed
	 * it rather than at the one that would have evaluated it.
	 */
	@Test
	void theOriginIsRejected() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			assertThrows( IllegalArgumentException.class , () -> cache.setPosition( Vector3.zero() ) ,
					"The origin must be rejected before anything else happens." );
			cache.setPosition( INITIAL_POSITION );
			assertThrows( IllegalArgumentException.class , () -> cache.setPosition( Vector3.zero() ) ,
					"The origin must be rejected once a position has been set too." );
			// A position whose squared norm underflows is the origin as far as the decorated model is concerned, since it
			// derives the radius from that square. Testing each component against zero would let it past.
			Vector3 underflowing = Vector3.fromComponents( 1.0e-200 , 0.0 , 0.0 );
			assertEquals( 0.0 , underflowing.norm() , 0.0 , "This position is expected to underflow to a zero radius." );
			assertThrows( IllegalArgumentException.class , () -> cache.setPosition( underflowing ) ,
					"A position that underflows to a zero radius must be rejected like the origin." );
			assertEquals( 1 , model.callCount.get() , "No rejected position may reach the decorated model." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that a model that has not been started refuses positions.
	 */
	@Test
	void aModelThatIsNotStartedRefusesPositions() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = new AsynchronousWorldMagneticModel( model );
		assertThrows( IllegalStateException.class , () -> cache.setPosition( INITIAL_POSITION ) ,
				"A model that is not started must refuse a position." );
		assertEquals( 0 , model.callCount.get() , "Nothing may reach the decorated model before starting." );
	}


	/**
	 * Tests that a stopped model keeps its field, refuses new positions, and stops evaluating.
	 */
	@Test
	void aStoppedModelKeepsItsFieldAndRefusesPositions() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );
		double stored = cache.getMagneticField().x();

		cache.stop();
		int settled = model.callCount.get();
		assertEquals( stored , cache.getMagneticField().x() , 0.0 ,
				"What was already computed must stay readable after stopping." );
		assertThrows( IllegalStateException.class ,
				() -> cache.setPosition( shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS ) ) ,
				"A stopped model must not accept a position it will never evaluate." );
		Thread.sleep( 50L );
		assertEquals( settled , model.callCount.get() , "A stopped model must not evaluate anything further." );
		cache.stop();
	}


	/**
	 * Tests that a stopped model can be started again, and works as before.
	 */
	@Test
	void aStoppedModelCanBeStartedAgain() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );
		cache.stop();

		cache.start();
		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitField( cache , expectedField( far ) );
		cache.stop();
	}


	/**
	 * Tests that starting an already started model, and stopping an already stopped one, do nothing.
	 * <p>
	 * The thread count is what matters in the first case.
	 * A second start that created a second thread would leave the first one parked with nothing left to wake it.
	 */
	@Test
	void startingAndStoppingAreIdempotent() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		int before = liveRecomputeThreads();
		AsynchronousWorldMagneticModel cache = build( model );

		cache.setPosition( INITIAL_POSITION );
		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitField( cache , expectedField( far ) );
		Thread.sleep( 50L );

		cache.start();
		cache.start();
		assertEquals( 1 , liveRecomputeThreads() - before , "Starting more than once must not create another thread." );

		cache.stop();
		cache.stop();
		assertEquals( 0 , liveRecomputeThreads() - before , "Stopping must leave no thread behind." );
	}


	/**
	 * Tests that {@link AsynchronousWorldMagneticModel#stop()} waits for an evaluation already under way.
	 */
	@Test
	void stopWaitsForAnEvaluationUnderWay() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			model.blockOn = new CountDownLatch( 1 );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			awaitCallCount( model , 2 );

			Thread releaser = new Thread( () -> {
				try {
					Thread.sleep( 50L );
				} catch( InterruptedException e ) {
					Thread.currentThread().interrupt();
				}
				model.blockOn.countDown();
			} );
			releaser.setDaemon( true );
			releaser.start();

			cache.stop();
			assertEquals( expectedField( far ).x() , cache.getMagneticField().x() , 0.0 ,
					"stop() must return only once the evaluation under way has been published." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that the decimal year is only accepted while the model is stopped, and that it discards the stored field.
	 * <p>
	 * Propagating the coefficients rewrites the arrays every evaluation reads, so doing it under a running evaluation
	 * would corrupt that evaluation.
	 * The stored field belongs to the coefficients it was computed with, so it cannot survive the change.
	 */
	@Test
	void theDecimalYearIsOnlyAcceptedWhileStopped() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );

		assertThrows( IllegalStateException.class , () -> cache.setDecimalYear( 2030.0 ) ,
				"A started model must refuse to have its coefficients rewritten." );

		cache.stop();
		cache.setDecimalYear( 2030.0 );
		assertEquals( 2030.0 , cache.decimalYear() , 0.0 , "The decimal year must reach the decorated model." );
		assertThrows( IllegalStateException.class , () -> cache.getMagneticField() ,
				"The field of the old coefficients must not survive the change." );

		cache.start();
		cache.setPosition( INITIAL_POSITION );
		assertEquals( expectedField( INITIAL_POSITION ).x() , cache.getMagneticField().x() , 0.0 ,
				"The model must work again once a position has been set." );
		cache.stop();
	}


	/**
	 * Tests that a non-positive minimum distance is rejected, since it would make every call evaluate.
	 */
	@Test
	void aNonPositiveMinimumDistanceIsRejected() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = new AsynchronousWorldMagneticModel( model );
		assertThrows( IllegalArgumentException.class , () -> cache.setMinimumDistanceBetweenEvaluations( 0.0 ) ,
				"Zero." );
		assertThrows( IllegalArgumentException.class , () -> cache.setMinimumDistanceBetweenEvaluations( -1.0 ) ,
				"Negative." );
		assertThrows( IllegalArgumentException.class , () -> cache.setMinimumDistanceBetweenEvaluations( Double.NaN ) ,
				"NaN." );
	}


	/**
	 * Tests that the maximum distance must be larger than the minimum one, and the minimum smaller than the maximum.
	 * <p>
	 * Otherwise every evaluation would be taken for a jump.
	 */
	@Test
	void distancesThatDoNotLeaveRoomBetweenThemAreRejected() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = new AsynchronousWorldMagneticModel( model );
		double minimum = cache.minimumDistanceBetweenEvaluations();
		assertThrows( IllegalArgumentException.class , () -> cache.setMaximumDistanceBetweenEvaluations( minimum ) ,
				"A maximum equal to the minimum." );
		assertThrows( IllegalArgumentException.class , () -> cache.setMaximumDistanceBetweenEvaluations( 0.5 * minimum ) ,
				"A maximum smaller than the minimum." );
		assertThrows( IllegalArgumentException.class , () -> cache.setMaximumDistanceBetweenEvaluations( Double.NaN ) ,
				"NaN." );
		double maximum = cache.maximumDistanceBetweenEvaluations();
		assertThrows( IllegalArgumentException.class , () -> cache.setMinimumDistanceBetweenEvaluations( maximum ) ,
				"A minimum equal to the maximum." );
	}


	/**
	 * Tests that what does not depend on the evaluation point is passed straight through to the decorated model.
	 */
	@Test
	void modelDescriptionIsDelegated() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousWorldMagneticModel cache = new AsynchronousWorldMagneticModel( model );

		assertEquals( model.epoch() , cache.epoch() , 0.0 , "Epoch." );
		assertEquals( model.modelName() , cache.modelName() , "Model name." );
		assertEquals( model.releaseDate() , cache.releaseDate() , "Release date." );
		assertEquals( model.maximumDegree() , cache.maximumDegree() , "Maximum degree." );
		assertEquals( model.decimalYear() , cache.decimalYear() , 0.0 , "Decimal year." );
		assertEquals( model.gaussG( 2 , 1 ) , cache.gaussG( 2 , 1 ) , 0.0 , "Gauss g." );
		assertEquals( model.gaussH( 2 , 1 ) , cache.gaussH( 2 , 1 ) , 0.0 , "Gauss h." );
	}



	////////////////////////////////////////////////////////////////
	/// PRIVATE STATIC METHODS
	////////////////////////////////////////////////////////////////

	/**
	 * Returns a started decorator over a model, with the test's minimum distance between evaluations.
	 *
	 * @param model		model to decorate.
	 * @return	decorator over the model.
	 */
	private static AsynchronousWorldMagneticModel build( ControllableModel model )
	{
		AsynchronousWorldMagneticModel cache = new AsynchronousWorldMagneticModel( model );
		cache.setMinimumDistanceBetweenEvaluations( MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.start();
		return cache;
	}


	/**
	 * Returns how many evaluating threads are alive.
	 *
	 * @return	number of live threads created by {@link AsynchronousWorldMagneticModel#start()}.
	 */
	private static int liveRecomputeThreads()
	{
		int count = 0;
		for( Thread thread : Thread.getAllStackTraces().keySet() ) {
			if(  thread.isAlive()  &&  thread.getName().startsWith( "AsynchronousWorldMagneticModel-recompute" )  ) {
				count++;
			}
		}
		return count;
	}


	/**
	 * Returns the processor time the evaluating thread has used, in [ns], or a negative value if it cannot be measured.
	 *
	 * @return	processor time used by the evaluating thread. [ns]
	 */
	private static long recomputeThreadCpuNanos()
	{
		ThreadMXBean threads = ManagementFactory.getThreadMXBean();
		if(  !threads.isThreadCpuTimeSupported()  ||  !threads.isThreadCpuTimeEnabled()  ) {
			return -1L;
		}
		for( long id : threads.getAllThreadIds() ) {
			ThreadInfo info = threads.getThreadInfo( id );
			if(  info != null  &&  info.getThreadName().startsWith( "AsynchronousWorldMagneticModel-recompute" )  ) {
				return threads.getThreadCpuTime( id );
			}
		}
		return -1L;
	}


	/**
	 * Returns how many times a text occurs in another one.
	 *
	 * @param text		text to count.
	 * @param within	text to count it in.
	 * @return	number of occurrences.
	 */
	private static int occurrencesOf( String text , String within )
	{
		return ( within.split( Pattern.quote( text ) , -1 ).length - 1 );
	}


	/**
	 * Returns a position displaced from another one by a known distance along the first axis.
	 *
	 * @param position	position to displace. [m]
	 * @param distance	distance to displace it by. [m]
	 * @return	displaced position. [m]
	 */
	private static Vector3 shifted( Vector3 position , double distance )
	{
		return Vector3.fromComponents( position.x() + distance , position.y() , position.z() );
	}


	/**
	 * Blocks until the model has been evaluated the expected number of times, or fails the test after
	 * {@link #TIMEOUT_MILLISECONDS}.
	 *
	 * @param model			model to watch.
	 * @param expectedCount	number of evaluations expected.
	 * @throws InterruptedException		if the waiting is interrupted.
	 */
	private static void awaitCallCount( ControllableModel model , int expectedCount ) throws InterruptedException
	{
		long deadline = System.nanoTime() + TIMEOUT_MILLISECONDS * 1000000L;
		while(  model.callCount.get() != expectedCount  &&  System.nanoTime() < deadline  ) {
			Thread.sleep( 1L );
		}
		assertEquals( expectedCount , model.callCount.get() , "Unexpected number of evaluations." );
	}


	/**
	 * Blocks until the decorator reports the expected field, or fails the test after {@link #TIMEOUT_MILLISECONDS}.
	 *
	 * @param cache			decorator to watch.
	 * @param expected		field the decorator is expected to end up reporting. [T]
	 * @throws InterruptedException		if the waiting is interrupted.
	 */
	private static void awaitField( AsynchronousWorldMagneticModel cache , Vector3 expected )
			throws InterruptedException
	{
		long deadline = System.nanoTime() + TIMEOUT_MILLISECONDS * 1000000L;
		while(  cache.getMagneticField().x() != expected.x()  &&  System.nanoTime() < deadline  ) {
			Thread.sleep( 1L );
		}
		assertEquals( expected.x() , cache.getMagneticField().x() , 0.0 ,
				"The decorator never caught up with the last position set." );
	}


	/**
	 * Returns the field the {@link ControllableModel} produces at a position.
	 *
	 * @param position	evaluation point. [m]
	 * @return	expected magnetic field. [T]
	 */
	private static Vector3 expectedField( Vector3 position )
	{
		return Vector3.fromComponents( 1.0e-12 * position.x() , 1.0e-12 * position.y() , 1.0e-12 * position.z() );
	}


	/**
	 * Returns a stream over {@link #SYNTHETIC_COF}.
	 *
	 * @return	stream over the synthetic {@code .COF} content.
	 */
	private static InputStream syntheticCofStream()
	{
		return new ByteArrayInputStream( SYNTHETIC_COF.getBytes( StandardCharsets.US_ASCII ) );
	}



	////////////////////////////////////////////////////////////////
	/// PRIVATE CLASSES
	////////////////////////////////////////////////////////////////

	/**
	 * {@link WorldMagneticModel} whose evaluation is replaced by something cheap, counted, and controllable.
	 * <p>
	 * It reproduces the two behaviours of the real class that the decorator has to cope with.
	 * The field is computed when the position is set.
	 * {@link #getMagneticField()} hands out the same instance every time.
	 */
	private static final class ControllableModel
		extends WorldMagneticModel
	{
		/**
		 * Number of times {@link #setPosition(Vector3)} has been entered.
		 */
		private final AtomicInteger callCount = new AtomicInteger( 0 );

		/**
		 * Latch every evaluation waits on, or {@code null} to evaluate immediately.
		 */
		private volatile CountDownLatch blockOn = null;

		/**
		 * How long every evaluation takes, standing in for what a real evaluation costs. [ms]
		 */
		private volatile long workMilliseconds = 0L;

		/**
		 * Magnetic field, reused on every evaluation exactly as the real class does.
		 */
		private final Vector3 reusedMagneticField = Vector3.zero();


		/**
		 * Constructs a {@link ControllableModel} over the synthetic coefficients.
		 *
		 * @throws IOException	if the synthetic coefficients cannot be read.
		 */
		private ControllableModel() throws IOException
		{
			super( syntheticCofStream() );
		}


		/**
		 * {@inheritDoc}
		 * <p>
		 * Counts the call, takes as long as the test has asked it to, and computes the stand-in field.
		 */
		@Override
		public void setPosition( Vector3 position )
		{
			this.callCount.incrementAndGet();
			CountDownLatch latch = this.blockOn;
			if(  latch != null  ) {
				try {
					latch.await( TIMEOUT_MILLISECONDS , TimeUnit.MILLISECONDS );
				} catch( InterruptedException e ) {
					Thread.currentThread().interrupt();
				}
			}
			if(  this.workMilliseconds > 0L  ) {
				try {
					Thread.sleep( this.workMilliseconds );
				} catch( InterruptedException e ) {
					Thread.currentThread().interrupt();
				}
			}
			Vector3 field = expectedField( position );
			this.reusedMagneticField.setX( field.x() );
			this.reusedMagneticField.setY( field.y() );
			this.reusedMagneticField.setZ( field.z() );
		}


		/**
		 * {@inheritDoc}
		 */
		@Override
		public Vector3 getMagneticField()
		{
			return this.reusedMagneticField;
		}
	}

}
