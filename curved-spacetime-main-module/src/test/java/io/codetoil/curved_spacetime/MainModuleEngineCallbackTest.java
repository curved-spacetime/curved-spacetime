/**
 * Curved Spacetime is a work-in-progress easy-to-use modular simulator for General Relativity.<br>
 * Copyright (C) 2023-2026 Angelina Michalek / Anthony Michalek (Codetoil)<br>
 * Copyright (C) 2026 Beehtrix <walkin_danger@hotmail.com><br>
 * <br>
 * This file is part of Curved Spacetime<br>
 * <br>
 * This program is free software: you can redistribute it and/or modify <br>
 * it under the terms of the GNU General Public License as published by <br>
 * the Free Software Foundation, either version 3 of the License, or <br>
 * (at your option) any later version.<br>
 * <br>
 * This program is distributed in the hope that it will be useful,<br>
 * but WITHOUT ANY WARRANTY; without even the implied warranty of<br>
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the<br>
 * GNU General Public License for more details.<br>
 * <br>
 * You should have received a copy of the GNU General Public License<br>
 * along with this program.  If not, see <a href="https://www.gnu.org/licenses/">https://www.gnu.org/licenses/</a>.<br>
 */

package io.codetoil.curved_spacetime;

import io.codetoil.curved_spacetime.api.Engine;
import io.codetoil.curved_spacetime.api.MainCallback;
import io.codetoil.curved_spacetime.api.scene.SceneCallback;
import io.codetoil.curved_spacetime.loader.CurvedSpacetimeLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the callback shutdown requirements of the Engine Specification against {@link MainModuleEngineImpl}.
 * <p>
 * Covers R47 and R48: once {@code clean()} has been called, a registration whose {@code init} has not started is
 * ignored and its future completes normally, even when the registration was queued before the call.
 */
class MainModuleEngineCallbackTest
{
	/**
	 * The configuration path {@link MainModuleConfig} writes relative to the working directory.
	 */
	private static final Path CONFIG_PATH = Path.of("config/curved-spacetime-main-module.config");

	/**
	 * The engine under test, cleaned up in {@link #tearDown()} if a test leaves it running.
	 */
	private MainModuleEngineImpl engine;

	/**
	 * Stops the engine and removes the configuration file it wrote.
	 *
	 * @throws IOException
	 * 		if the configuration file cannot be deleted
	 */
	@AfterEach
	void tearDown() throws IOException
	{
		if (this.engine != null)
		{
			this.engine.clean();
		}
		Files.deleteIfExists(MainModuleEngineCallbackTest.CONFIG_PATH);
	}

	/**
	 * R48 — a registration queued before clean() must not run its init, and its future must complete normally.
	 *
	 * @throws Exception
	 * 		if waiting for the callback lifecycle fails
	 */
	@Test
	void ignoresRegistrationQueuedBeforeClean() throws Exception
	{
		FakeLoader loader = new FakeLoader();
		this.engine = new MainModuleEngineImpl(loader);
		CountDownLatch blockerInitialized = new CountDownLatch(1);
		CountDownLatch blockerLooping = new CountDownLatch(1);
		CountDownLatch queuedRegistration = new CountDownLatch(1);
		CountDownLatch blockerCleaned = new CountDownLatch(1);
		MainCallback blocker = new MainCallback(this.engine)
		{
			@Override
			public void init()
			{
				blockerInitialized.countDown();
			}

			@Override
			public void loop()
			{
				blockerLooping.countDown();
				try
				{
					queuedRegistration.await(2, TimeUnit.SECONDS);
				} catch (InterruptedException ex)
				{
					Thread.currentThread().interrupt();
				}
				this.engine.clean();
			}

			@Override
			public void clean()
			{
				blockerCleaned.countDown();
			}
		};
		CompletableFuture<Void> blockerFuture = this.engine.registerMainCallback(blocker);
		assertTrue(blockerInitialized.await(2, TimeUnit.SECONDS), "blocker init must run first");
		blockerFuture.get(2, TimeUnit.SECONDS);
		assertTrue(blockerLooping.await(2, TimeUnit.SECONDS), "blocker loop must hold the callback thread");

		AtomicInteger lateInitCalls = new AtomicInteger();
		AtomicInteger lateCleanCalls = new AtomicInteger();
		MainCallback late = new MainCallback(this.engine)
		{
			@Override
			public void init()
			{
				lateInitCalls.incrementAndGet();
			}

			@Override
			public void loop()
			{
			}

			@Override
			public void clean()
			{
				lateCleanCalls.incrementAndGet();
			}
		};
		CompletableFuture<Void> lateFuture = this.engine.registerMainCallback(late);
		AtomicInteger generatorCalls = new AtomicInteger();
		AtomicInteger generatorInitCalls = new AtomicInteger();
		AtomicInteger generatorCleanCalls = new AtomicInteger();
		CompletableFuture<Void> generatorFuture = this.engine.registerSceneCallbackGenerator(scene -> {
			generatorCalls.incrementAndGet();
			return new SceneCallback(this.engine, scene)
			{
				@Override
				public void init()
				{
					generatorInitCalls.incrementAndGet();
				}

				@Override
				public void loop()
				{
				}

				@Override
				public void clean()
				{
					generatorCleanCalls.incrementAndGet();
				}
			};
		});
		queuedRegistration.countDown();

		assertTrue(blockerCleaned.await(2, TimeUnit.SECONDS), "clean() must run on the callback thread");
		assertNull(lateFuture.get(2, TimeUnit.SECONDS), "a queued registration's future must complete normally");
		assertEquals(0, lateInitCalls.get(), "a queued registration must not call init after clean()");
		assertEquals(0, lateCleanCalls.get(), "an ignored callback must not be cleaned");
		assertNull(generatorFuture.get(2, TimeUnit.SECONDS),
				"a queued generator registration's future must complete normally");
		assertEquals(0, generatorCalls.get(), "a queued generator must not be applied after clean()");
		assertEquals(0, generatorInitCalls.get(), "a queued generator's callback must not call init after clean()");
		assertEquals(0, generatorCleanCalls.get(), "an ignored generator's callback must not be cleaned");
	}

	/**
	 * R48 — a registration made after clean() completes normally at once and never calls init.
	 */
	@Test
	void ignoresRegistrationAfterClean()
	{
		this.engine = new MainModuleEngineImpl(new FakeLoader());
		this.engine.clean();

		AtomicInteger initCalls = new AtomicInteger();
		MainCallback late = new MainCallback(this.engine)
		{
			@Override
			public void init()
			{
				initCalls.incrementAndGet();
			}

			@Override
			public void loop()
			{
			}

			@Override
			public void clean()
			{
			}
		};

		CompletableFuture<Void> future = this.engine.registerMainCallback(late);
		AtomicInteger generatorCalls = new AtomicInteger();
		CompletableFuture<Void> generatorFuture = this.engine.registerSceneCallbackGenerator(scene -> {
			generatorCalls.incrementAndGet();
			return new SceneCallback(this.engine, scene)
			{
				@Override
				public void init()
				{
				}

				@Override
				public void loop()
				{
				}

				@Override
				public void clean()
				{
				}
			};
		});

		assertTrue(future.isDone(), "a registration after clean() must complete immediately");
		assertFalse(future.isCompletedExceptionally(), "a registration after clean() must complete normally");
		assertEquals(0, initCalls.get(), "a registration after clean() must not call init");
		assertTrue(generatorFuture.isDone(), "a generator registration after clean() must complete immediately");
		assertFalse(generatorFuture.isCompletedExceptionally(),
				"a generator registration after clean() must complete normally");
		assertEquals(0, generatorCalls.get(), "a generator registration after clean() must not run the generator");
	}

	/**
	 * A loader with no module entrypoints, so constructing the engine starts only its callback executor.
	 */
	private static final class FakeLoader implements CurvedSpacetimeLoader
	{
		/**
		 * The engine passed to {@link #prepareModInit}.
		 */
		private Engine engine;

		@Override
		public void prepareModInit(Path path, Engine engine)
		{
			this.engine = engine;
		}

		@Override
		public <E> List<E> getEntrypoints(String name, Class<E> moduleInitializerClass)
		{
			return List.of();
		}

		@Override
		public <E> void invokeEntrypoints(String name, Class<E> moduleInitializerClass,
										  Consumer<? super E> moduleInitializerConsumer)
		{
		}

		@Override
		public Engine getEngine()
		{
			return this.engine;
		}
	}
}
