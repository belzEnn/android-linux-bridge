use adw::prelude::*;
use gtk::glib;
use serde_json::{Value, json};

pub fn card(parent: &adw::ApplicationWindow) -> gtk::Box {
    let card = gtk::Box::new(gtk::Orientation::Vertical, 8);
    card.add_css_class("overview-card");
    let heading = gtk::Label::new(Some("Custom commands"));
    heading.add_css_class("heading");
    heading.set_xalign(0.0);
    card.append(&heading);
    let edit = gtk::Button::with_label("Edit commands…");
    edit.set_halign(gtk::Align::Start);
    card.append(&edit);
    let parent = parent.downgrade();
    edit.connect_clicked(move |_| {
        if let Some(parent) = parent.upgrade() {
            open_editor(&parent);
        }
    });
    card
}

fn open_editor(parent: &adw::ApplicationWindow) {
    let window = gtk::Window::builder()
        .title("Custom commands")
        .transient_for(parent)
        .modal(true)
        .default_width(540)
        .default_height(420)
        .build();
    let content = gtk::Box::new(gtk::Orientation::Vertical, 12);
    content.set_margin_start(16);
    content.set_margin_end(16);
    content.set_margin_top(16);
    content.set_margin_bottom(16);
    let hint = gtk::Label::new(Some(
        "Enter a JSON array. Each command needs an id, a label and an argv array containing the program and each argument.",
    ));
    hint.set_xalign(0.0);
    hint.set_wrap(true);
    content.append(&hint);
    let example = gtk::Label::new(Some(
        r#"[{"id":"mute","label":"Mute","argv":["wpctl","set-mute","@DEFAULT_AUDIO_SINK@","1"]}]"#,
    ));
    example.set_xalign(0.0);
    example.set_selectable(true);
    example.set_wrap(true);
    example.set_wrap_mode(gtk::pango::WrapMode::WordChar);
    example.add_css_class("monospace");
    content.append(&example);
    let editor = gtk::TextView::builder()
        .editable(false)
        .monospace(true)
        .wrap_mode(gtk::WrapMode::WordChar)
        .build();
    let scroller = gtk::ScrolledWindow::builder()
        .vexpand(true)
        .has_frame(true)
        .child(&editor)
        .build();
    content.append(&scroller);
    let status = gtk::Label::new(Some("Loading commands…"));
    status.set_xalign(0.0);
    status.set_wrap(true);
    content.append(&status);
    let save = gtk::Button::with_label("Save commands");
    save.set_sensitive(false);
    save.set_halign(gtk::Align::End);
    save.add_css_class("suggested-action");
    content.append(&save);

    let buffer = editor.buffer();
    save.connect_clicked({
        let status = status.clone();
        let window = window.downgrade();
        move |button| {
            let text = buffer.text(&buffer.start_iter(), &buffer.end_iter(), false);
            let commands = match serde_json::from_str::<Value>(&text) {
                Ok(value) => value,
                Err(error) => {
                    status.set_label(&error.to_string());
                    return;
                }
            };
            let button = button.clone();
            button.set_sensitive(false);
            let status = status.clone();
            let window = window.clone();
            glib::spawn_future_local(async move {
                match crate::ipc::request_from_ui::<Value>(
                    "command.config.set",
                    json!({"commands": commands}),
                )
                .await
                {
                    Ok(_) => {
                        if let Some(window) = window.upgrade() {
                            window.close();
                        }
                    }
                    Err(error) => {
                        status.set_label(&error);
                        button.set_sensitive(true);
                    }
                }
            });
        }
    });
    window.set_child(Some(&content));
    window.present();

    glib::spawn_future_local(async move {
        match crate::ipc::request_from_ui::<Value>("command.config.get", json!({})).await {
            Ok(config) => {
                if let Ok(text) = serde_json::to_string_pretty(&config["commands"]) {
                    editor.buffer().set_text(&text);
                    editor.set_editable(true);
                    save.set_sensitive(true);
                    status.set_label("");
                }
            }
            Err(error) => status.set_label(&error),
        }
    });
}
