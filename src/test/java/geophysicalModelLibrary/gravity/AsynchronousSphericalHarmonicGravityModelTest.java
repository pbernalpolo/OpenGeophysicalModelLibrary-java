package geophysicalModelLibrary.gravity;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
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
 * Implements test methods for {@link AsynchronousSphericalHarmonicGravityModel}.
 * <p>
 * The decorated model is a {@link ControllableModel}.
 * It is a real {@link SphericalHarmonicGravityModel}, loaded from a synthetic two-degree {@code .gfc}, whose evaluation
 * is replaced by something cheap, counted, and controllable.
 * That makes observable both what the decorator decides and when it decides it.
 * It also keeps the tests free of the large coefficient file, and of a millisecond per evaluation.
 */
public class AsynchronousSphericalHarmonicGravityModelTest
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
	 * Minimal {@code .gfc} content, enough for {@link SphericalHarmonicGravityModel} to load.
	 */
	private static final String SYNTHETIC_GFC =
			"modelname synthetic\n" +
			"earth_gravity_constant 3.986004415e+14\n" +
			"radius 6378136.3\n" +
			"max_degree 2\n" +
			"norm fully_normalized\n" +
			"tide_system tide_free\n" +
			"end_of_head\n" +
			"gfc 0 0  1.000000000000e+00  0.000000000000e+00\n" +
			"gfc 1 0  0.000000000000e+00  0.000000000000e+00\n" +
			"gfc 1 1  0.000000000000e+00  0.000000000000e+00\n" +
			"gfc 2 0 -4.841651437908e-04  0.000000000000e+00\n" +
			"gfc 2 1 -2.066155090741e-10  1.384413891379e-09\n" +
			"gfc 2 2  2.439383573283e-06 -1.400273703565e-06\n";



	////////////////////////////////////////////////////////////////
	/// TEST METHODS
	////////////////////////////////////////////////////////////////

	/**
	 * Tests that the first position is evaluated before the call returns, so that the getters that follow it answer
	 * exactly as the decorated model's would.
	 * <p>
	 * It is the one call that does wait, because until it has run there is nothing for a getter to answer with.
	 */
	@Test
	void theFirstPositionIsEvaluatedBeforeReturning() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			assertEquals( 1 , model.callCount.get() , "The first position must be evaluated." );
			assertEquals( expectedPotential( INITIAL_POSITION ) , cache.getGravitationalPotential() , 0.0 ,
					"The getters must answer for the first position right away." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that reading a quantity before any position has been set fails loudly instead of inventing one.
	 */
	@Test
	void gettersBeforeAnyPositionFail() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		assertThrows( IllegalStateException.class , () -> cache.getGravityVector() , "Gravity vector." );
		assertThrows( IllegalStateException.class , () -> cache.getGravitationalPotential() , "Potential." );
		assertThrows( IllegalStateException.class , () -> cache.getHeightAnomaly() , "Height anomaly." );
		assertThrows( IllegalStateException.class , () -> cache.getGeoidUndulation() , "Geoid undulation." );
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );

		for( double distance=0.0; distance<MINIMUM_DISTANCE_BETWEEN_EVALUATIONS; distance+=50.0 ) {
			cache.setPosition( shifted( INITIAL_POSITION , distance ) );
		}
		assertEquals( 1 , model.callCount.get() ,
				"No position inside the minimum distance may evaluate the model." );
		assertEquals( expectedPotential( INITIAL_POSITION ) , cache.getGravitationalPotential() , 0.0 ,
				"The stored quantities must still be the ones of the evaluated point." );

		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitCallCount( model , 2 );
		awaitPotential( cache , expectedPotential( far ) );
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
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
	 * Tests that a jump is evaluated before the call returns, so that the getters never answer for a distant point.
	 */
	@Test
	void aJumpIsEvaluatedBeforeReturning() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			Vector3 jumped = shifted( INITIAL_POSITION , 2.0 * cache.maximumDistanceBetweenEvaluations() );
			cache.setPosition( jumped );
			assertEquals( 2 , model.callCount.get() , "The jump must be evaluated." );
			assertEquals( expectedPotential( jumped ) , cache.getGravitationalPotential() , 0.0 ,
					"The getters must answer for the jump right away." );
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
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
		assertEquals( 2 , occurrencesOf( "Warning: AsynchronousSphericalHarmonicGravityModel:" , printed.toString( "UTF-8" ) ) ,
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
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

			assertEquals( expectedPotential( jumped ) , cache.getGravitationalPotential() , 0.0 ,
					"The jump must be published after the evaluation under way." );
			Thread.sleep( 100L );
			assertEquals( 3 , model.callCount.get() , "Nothing may be evaluated after the jump." );
			assertEquals( expectedPotential( jumped ) , cache.getGravitationalPotential() , 0.0 ,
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			cache.setMaximumDistanceBetweenEvaluations( 2.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			assertEquals( 2.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS , cache.maximumDistanceBetweenEvaluations() , 0.0 ,
					"Configured distance." );

			Vector3 jumped = shifted( INITIAL_POSITION , 3.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( jumped );
			assertEquals( 2 , model.callCount.get() , "3000 m is beyond the configured 2000 m." );
			assertEquals( expectedPotential( jumped ) , cache.getGravitationalPotential() , 0.0 ,
					"A jump must be evaluated before returning." );
		} finally {
			cache.stop();
		}
	}

	/**
	 * Tests that every quantity comes from the same evaluation.
	 * <p>
	 * The height anomaly and the geoid undulation are derived from evaluator state that the next
	 * {@link SphericalHarmonicGravityModel#setPosition(Vector3)} overwrites.
	 * A decorator that read them lazily, rather than at evaluation time, would mix quantities belonging to different
	 * points.
	 */
	@Test
	void allQuantitiesComeFromTheSameEvaluation() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( INITIAL_POSITION );
		cache.setPosition( far );
		awaitPotential( cache , expectedPotential( far ) );

		assertEquals( expectedPotential( far ) , cache.getGravitationalPotential() , 0.0 , "Potential." );
		assertEquals( expectedHeightAnomaly( far ) , cache.getHeightAnomaly() , 0.0 , "Height anomaly." );
		assertEquals( expectedGeoidUndulation( far ) , cache.getGeoidUndulation() , 0.0 , "Geoid undulation." );
		assertEquals( expectedGravityVector( far ).x() , cache.getGravityVector().x() , 0.0 , "Gravity vector." );
		cache.stop();
	}


	/**
	 * Tests that the gravity vector handed out is not the instance the decorated model reuses.
	 * <p>
	 * {@link SphericalHarmonicGravityModel#getGravityVector()} returns the same instance on every call, and overwrites
	 * its components on every evaluation.
	 * Passing that instance on would make every vector already handed out change silently at the next evaluation.
	 * A reader looking at it while an evaluation runs could also see components belonging to two different points.
	 */
	@Test
	void gravityVectorIsCopiedOutOfTheReusedInstance() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );

		Vector3 first = cache.getGravityVector();
		assertNotSame( model.getGravityVector() , first ,
				"The decorator must not hand out the instance the decorated model reuses." );
		double firstX = first.x();

		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitPotential( cache , expectedPotential( far ) );
		assertEquals( firstX , first.x() , 0.0 ,
				"A vector already handed out must not change when a later evaluation completes." );
		assertNotSame( first , cache.getGravityVector() , "A new evaluation must publish a new vector." );
		cache.stop();
	}


	/**
	 * Tests that the caller may reuse the vector it passes.
	 */
	@Test
	void callerMayReuseThePositionVector() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );

		Vector3 position = INITIAL_POSITION.copy();
		cache.setPosition( position );
		double expected = expectedPotential( INITIAL_POSITION );
		position.setX( position.x() + 1.0e6 );
		assertEquals( expected , cache.getGravitationalPotential() , 0.0 ,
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
	void aPositionHandedToTheBackgroundIsCopiedToo() throws IOException, InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			double expected = expectedPotential( far );
			model.blockOn = new CountDownLatch( 1 );
			cache.setPosition( far );
			// The evaluation is now inside the model, before it has looked at any component. Overwrite the vector.
			far.setX( far.x() + 1.0e6 );
			model.blockOn.countDown();

			awaitPotential( cache , expected );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that, once the first evaluation is done, a background evaluation never makes the caller wait: the getters
	 * keep the previous quantities while it runs, and the new ones appear once it completes.
	 */
	@Test
	void aBackgroundRecomputeDoesNotBlockTheCaller() throws IOException, InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			double stored = cache.getGravitationalPotential();

			// The evaluation will block inside the model until the latch is released, so the call below cannot have
			// waited for it: if it returns, it returned without the new quantities.
			model.blockOn = new CountDownLatch( 1 );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			assertEquals( stored , cache.getGravitationalPotential() , 0.0 ,
					"A caller must not wait for a background evaluation." );

			model.blockOn.countDown();
			awaitPotential( cache , expectedPotential( far ) );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that a point handed over while an evaluation was running is dropped if the evaluation that finished already
	 * covers it.
	 * <p>
	 * While an evaluation runs, the caller is still measuring its points against the older published evaluation.
	 * It therefore keeps handing points over, even though the one being computed will land much closer to them.
	 * Taking the last of those at face value costs an evaluation that changes nothing.
	 */
	@Test
	void aPointAlreadyCoveredByTheFinishedEvaluationIsDropped() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			// Hand over a far point and wait until the recompute thread is inside the model with it, so that the next
			// point cannot simply replace it in the slot.
			model.blockOn = new CountDownLatch( 1 );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			awaitCallCount( model , 2 );

			// Beyond the distance from what is published, but well inside it from the point being evaluated.
			Vector3 barelyFurther = shifted( INITIAL_POSITION , 2.0 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( barelyFurther );
			model.blockOn.countDown();

			awaitPotential( cache , expectedPotential( far ) );
			Thread.sleep( 100L );
			assertEquals( 2 , model.callCount.get() ,
					"The superseded point must not cost a third evaluation." );
			assertEquals( expectedPotential( far ) , cache.getGravitationalPotential() , 0.0 ,
					"The quantities must be the ones of the evaluation that ran." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that the recompute thread goes idle once it has caught up,
	 * rather than re-evaluating a point it has already done.
	 * <p>
	 * Two things could go wrong, and only one of them shows up in the evaluation count.
	 * The thread could re-evaluate a point it has already done, which the count catches.
	 * It could also spin without evaluating anything, which the count cannot see at all:
	 * the quantities would stay right while a processor burned continuously behind the caller's back.
	 * On a small target, that is the whole budget, so the thread's own processor time is measured here too.
	 */
	@Test
	void theRecomputeThreadGoesIdleWhenThereIsNothingToDo() throws IOException, InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			awaitPotential( cache , expectedPotential( far ) );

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
	 * Tests that requests do not accumulate: setting positions far faster than they can be evaluated must collapse them
	 * instead of queueing, and the last position set must still end up evaluated.
	 * <p>
	 * The second half is the interesting one, and it is why the model is made slow here.
	 * Almost every call then lands while an evaluation is running, which is exactly when a request can be dropped:
	 * the evaluation in flight started from an older point, and nothing else is going to look at the slot.
	 * Once the calls stop, a request dropped at that moment is lost for good, and the decorator never catches up.
	 */
	@Test
	void requestsCollapseAndTheLastPositionIsAlwaysEvaluated() throws IOException, InterruptedException
	{
		int callCount = 2000;
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );
			model.workMilliseconds = 1L;
			// The positions run far ahead of the slow evaluations on purpose. That is not a jump, so none may be taken
			// for one.
			cache.setMaximumDistanceBetweenEvaluations( 1.0e9 );

			Vector3 position = INITIAL_POSITION;
			for( int i=1; i<=callCount; i++ ) {
				// Every call is more than the minimum distance further on, so every call asks for an evaluation.
				position = shifted( INITIAL_POSITION , 1.1 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS * i );
				cache.setPosition( position );
			}

			// No more calls from here: only the background evaluation can still make progress.
			awaitPotential( cache , expectedPotential( position ) );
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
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
	 * <p>
	 * There is no thread to hand a point to, and evaluating it in the caller's thread instead would quietly be a
	 * different class.
	 */
	@Test
	void aModelThatIsNotStartedRefusesPositions() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = new AsynchronousSphericalHarmonicGravityModel( model );
		assertThrows( IllegalStateException.class , () -> cache.setPosition( INITIAL_POSITION ) ,
				"A model that is not started must refuse a position." );
		assertEquals( 0 , model.callCount.get() , "Nothing may reach the decorated model before starting." );
	}


	/**
	 * Tests that a stopped model keeps what it computed, refuses new positions, and stops evaluating.
	 */
	@Test
	void aStoppedModelKeepsItsQuantitiesAndRefusesPositions() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );
		double stored = cache.getGravitationalPotential();

		cache.stop();
		int settled = model.callCount.get();
		assertEquals( stored , cache.getGravitationalPotential() , 0.0 ,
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
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		cache.setPosition( INITIAL_POSITION );
		cache.stop();

		cache.start();
		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitPotential( cache , expectedPotential( far ) );
		cache.stop();
	}


	/**
	 * Tests that starting an already started model, and stopping an already stopped one, do nothing.
	 * <p>
	 * The thread count is what matters in the first case.
	 * A second start that created a second thread would leave the first one parked with nothing left to wake it,
	 * and the model would look perfectly healthy while leaking a thread per call.
	 */
	@Test
	void startingAndStoppingAreIdempotent() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		int before = liveRecomputeThreads();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );

		// Give the thread something to do and let it go back to parking. A second start has to be refused while it is
		// parked, since a parked thread that stops being the named one has nothing left to wake it.
		cache.setPosition( INITIAL_POSITION );
		Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.setPosition( far );
		awaitPotential( cache , expectedPotential( far ) );
		Thread.sleep( 50L );

		cache.start();
		cache.start();
		assertEquals( 1 , liveRecomputeThreads() - before , "Starting more than once must not create another thread." );

		cache.stop();
		cache.stop();
		assertEquals( expectedPotential( far ) , cache.getGravitationalPotential() , 0.0 ,
				"Stopping twice must change nothing." );
		assertEquals( 0 , liveRecomputeThreads() - before , "Stopping must leave no thread behind." );
	}


	/**
	 * Tests that {@link AsynchronousSphericalHarmonicGravityModel#stop()} waits for an evaluation already under way.
	 * <p>
	 * Returning while one is still running would let the quantities change after the caller believes the model is idle.
	 */
	@Test
	void stopWaitsForAnEvaluationUnderWay() throws IOException , InterruptedException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = build( model );
		try {
			cache.setPosition( INITIAL_POSITION );

			model.blockOn = new CountDownLatch( 1 );
			Vector3 far = shifted( INITIAL_POSITION , 1.5 * MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
			cache.setPosition( far );
			awaitCallCount( model , 2 );

			// Release the model from another thread, so that stop() below is the one that waits for it.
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
			assertEquals( expectedPotential( far ) , cache.getGravitationalPotential() , 0.0 ,
					"stop() must return only once the evaluation under way has been published." );
		} finally {
			cache.stop();
		}
	}


	/**
	 * Tests that a non-positive minimum distance is rejected, since it would make every call evaluate.
	 */
	@Test
	void aNonPositiveMinimumDistanceIsRejected() throws IOException
	{
		ControllableModel model = new ControllableModel();
		AsynchronousSphericalHarmonicGravityModel cache = new AsynchronousSphericalHarmonicGravityModel( model );
		assertThrows( IllegalArgumentException.class , () -> cache.setMinimumDistanceBetweenEvaluations( 0.0 ) , "Zero." );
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
		AsynchronousSphericalHarmonicGravityModel cache = new AsynchronousSphericalHarmonicGravityModel( model );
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
		AsynchronousSphericalHarmonicGravityModel cache = new AsynchronousSphericalHarmonicGravityModel( model );

		assertEquals( model.gravitationalParameter() , cache.gravitationalParameter() , 0.0 , "GM." );
		assertEquals( model.referenceRadius() , cache.referenceRadius() , 0.0 , "Reference radius." );
		assertEquals( model.maximumDegree() , cache.maximumDegree() , "Maximum degree." );
		assertEquals( model.modelName() , cache.modelName() , "Model name." );
		assertEquals( model.tideSystem() , cache.tideSystem() , "Tide system." );
		assertSame( model.referenceSystem() , cache.referenceSystem() , "Reference system." );
	}



	////////////////////////////////////////////////////////////////
	/// PRIVATE STATIC METHODS
	////////////////////////////////////////////////////////////////

	/**
	 * Returns a decorator over a model, with the test's minimum distance between evaluations.
	 *
	 * @param model		model to decorate.
	 * @return	decorator over the model.
	 */
	private static AsynchronousSphericalHarmonicGravityModel build( ControllableModel model )
	{
		AsynchronousSphericalHarmonicGravityModel cache = new AsynchronousSphericalHarmonicGravityModel( model );
		cache.setMinimumDistanceBetweenEvaluations( MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		cache.start();
		return cache;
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
			if(  info != null
					&&  info.getThreadName().startsWith( "AsynchronousSphericalHarmonicGravityModel-recompute" )  ) {
				return threads.getThreadCpuTime( id );
			}
		}
		return -1L;
	}


	/**
	 * Returns how many evaluating threads are alive.
	 *
	 * @return	number of live threads created by {@link AsynchronousSphericalHarmonicGravityModel#start()}.
	 */
	private static int liveRecomputeThreads()
	{
		int count = 0;
		for( Thread thread : Thread.getAllStackTraces().keySet() ) {
			if(  thread.isAlive()  &&  thread.getName().startsWith( "AsynchronousSphericalHarmonicGravityModel-recompute" )  ) {
				count++;
			}
		}
		return count;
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
	 * Blocks until the decorator reports the expected potential, or fails the test after {@link #TIMEOUT_MILLISECONDS}.
	 *
	 * @param cache				decorator to watch.
	 * @param expectedPotential	potential the decorator is expected to end up reporting. [m^2/s^2]
	 * @throws InterruptedException		if the waiting is interrupted.
	 */
	private static void awaitPotential( AsynchronousSphericalHarmonicGravityModel cache , double expectedPotential )
			throws InterruptedException
	{
		long deadline = System.nanoTime() + TIMEOUT_MILLISECONDS * 1000000L;
		while(  cache.getGravitationalPotential() != expectedPotential  &&  System.nanoTime() < deadline  ) {
			Thread.sleep( 1L );
		}
		assertEquals( expectedPotential , cache.getGravitationalPotential() , 0.0 ,
				"The decorator never caught up with the last position set." );
	}


	/**
	 * Returns the gravity vector the {@link ControllableModel} produces at a position.
	 *
	 * @param position	evaluation point. [m]
	 * @return	expected gravity vector. [m/s^2]
	 */
	private static Vector3 expectedGravityVector( Vector3 position )
	{
		return Vector3.fromComponents( 1.0e-6 * position.x() , 1.0e-6 * position.y() , 1.0e-6 * position.z() );
	}


	/**
	 * Returns the gravitational potential the {@link ControllableModel} produces at a position.
	 *
	 * @param position	evaluation point. [m]
	 * @return	expected gravitational potential. [m^2/s^2]
	 */
	private static double expectedPotential( Vector3 position )
	{
		return position.x() + 2.0 * position.y() + 3.0 * position.z();
	}


	/**
	 * Returns the height anomaly the {@link ControllableModel} produces at a position.
	 *
	 * @param position	evaluation point. [m]
	 * @return	expected height anomaly. [m]
	 */
	private static double expectedHeightAnomaly( Vector3 position )
	{
		return 1.0e-3 * position.x();
	}


	/**
	 * Returns the geoid undulation the {@link ControllableModel} produces at a position.
	 *
	 * @param position	evaluation point. [m]
	 * @return	expected geoid undulation. [m]
	 */
	private static double expectedGeoidUndulation( Vector3 position )
	{
		return 2.0e-3 * position.x();
	}


	/**
	 * Returns a stream over {@link #SYNTHETIC_GFC}.
	 *
	 * @return	stream over the synthetic {@code .gfc} content.
	 */
	private static InputStream syntheticGfcStream()
	{
		return new ByteArrayInputStream( SYNTHETIC_GFC.getBytes( StandardCharsets.US_ASCII ) );
	}



	////////////////////////////////////////////////////////////////
	/// PRIVATE CLASSES
	////////////////////////////////////////////////////////////////

	/**
	 * {@link SphericalHarmonicGravityModel} whose evaluation is replaced by something cheap, counted, and controllable.
	 * <p>
	 * It reproduces the two behaviours of the real class that the decorator has to cope with.
	 * Everything is computed when the position is set.
	 * {@link #getGravityVector()} hands out the same instance every time.
	 */
	private static final class ControllableModel
		extends SphericalHarmonicGravityModel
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
		 * How long every evaluation takes, standing in for what a real high-degree model costs. [ms]
		 */
		private volatile long workMilliseconds = 0L;

		/**
		 * Gravity vector, reused on every evaluation exactly as the real class does.
		 */
		private final Vector3 reusedGravityVector = Vector3.zero();

		/**
		 * Quantities of the last evaluation.
		 */
		private volatile double potential = 0.0 , heightAnomaly = 0.0 , geoidUndulation = 0.0;


		/**
		 * Constructs a {@link ControllableModel} over the synthetic coefficients.
		 *
		 * @throws IOException	if the synthetic coefficients cannot be read.
		 */
		private ControllableModel() throws IOException
		{
			super( syntheticGfcStream() , 2 );
		}


		/**
		 * {@inheritDoc}
		 * <p>
		 * Counts the call, takes as long as the test has asked it to, and computes the stand-in quantities.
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
			Vector3 gravityVector = expectedGravityVector( position );
			this.reusedGravityVector.setX( gravityVector.x() );
			this.reusedGravityVector.setY( gravityVector.y() );
			this.reusedGravityVector.setZ( gravityVector.z() );
			this.potential = expectedPotential( position );
			this.heightAnomaly = expectedHeightAnomaly( position );
			this.geoidUndulation = expectedGeoidUndulation( position );
		}


		/**
		 * {@inheritDoc}
		 */
		@Override
		public Vector3 getGravityVector()
		{
			return this.reusedGravityVector;
		}


		/**
		 * {@inheritDoc}
		 */
		@Override
		public double getGravitationalPotential()
		{
			return this.potential;
		}


		/**
		 * {@inheritDoc}
		 */
		@Override
		public double getHeightAnomaly()
		{
			return this.heightAnomaly;
		}


		/**
		 * {@inheritDoc}
		 */
		@Override
		public double getGeoidUndulation()
		{
			return this.geoidUndulation;
		}
	}

}
