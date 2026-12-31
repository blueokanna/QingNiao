//! Host-only allocation measurement for the SMS search index.
//! `cargo run --manifest-path rust/Cargo.toml --example search_memory --locked`
//! Measures requested Rust heap bytes. It excludes allocator overhead and all Android memory.

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

// The production crate exports a cdylib and a staticlib for Flutter. Compile
// just these two source modules into the example to keep the counter isolated.
#[allow(dead_code)]
mod core {
    pub mod utf16 {
        include!("../src/core/utf16.rs");
    }
    pub mod search {
        include!("../src/core/search.rs");
    }
}
use core::search::{Document, Index};

static LIVE: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);

struct Meter;

// SAFETY: All allocations and deallocations use System with their original
// pointer and layout. The counters perform no allocations themselves.
unsafe impl GlobalAlloc for Meter {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let ptr = unsafe { System.alloc(layout) };
        if !ptr.is_null() {
            let previous = LIVE.fetch_add(layout.size(), Relaxed);
            PEAK.fetch_max(previous + layout.size(), Relaxed);
        }
        ptr
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        LIVE.fetch_sub(layout.size(), Relaxed);
        unsafe { System.dealloc(ptr, layout) };
    }
}

#[global_allocator]
static ALLOCATOR: Meter = Meter;

fn sample(i: i64) -> Document {
    Document {
        id: i,
        thread_id: i % 2000,
        address: format!("155{:08}", (i % 2000) * 46711 % 100000000),
        body: format!(
            "Your verification code is {:06}. 青鸟快递，取件编号 {:010}。",
            (i * 7919) % 1000000,
            (i * 9876541) % 10000000000,
        ),
        date: i * 1000,
        read: i % 4 == 0,
    }
}

fn main() {
    const COUNT: i64 = 20_000;
    const PAGE: i64 = 384;
    let mut index = Index::default();
    let baseline = LIVE.load(Relaxed);
    PEAK.store(baseline, Relaxed);
    for first in (0..COUNT).step_by(PAGE as usize) {
        index.append((first..(first + PAGE).min(COUNT)).map(sample).collect());
    }
    let retained = LIVE.load(Relaxed) - baseline;
    let peak = PEAK.load(Relaxed) - baseline;
    assert_eq!(index.len() as i64, COUNT);
    eprintln!("rows={COUNT} retained_bytes={retained} peak_bytes={peak}");
    // The fixture dates are outside the rolling recency bonus. Redirect stdout
    // to compare the exact scores, ordering, snippets and highlight offsets.
    for query in [
        "青鸟",
        "verification",
        "1010",
        "155000",
        "0000",
        "取件编号",
        "ＧＯ",
        "680335",
        "1122334455",
        "0000012345",
    ] {
        println!("{query} {:?}", index.search(query, 100));
    }
}
