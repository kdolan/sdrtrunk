/*
 * *****************************************************************************
 * Copyright (C) 2014-2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.gui.playlist.streaming;

import io.github.dsheirer.audio.broadcast.FrequencyTalkgroups;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.TextArea;
import javafx.scene.control.Tooltip;

/**
 * Editor field for a stream's {@link FrequencyTalkgroups} list.
 */
public class FrequencyTalkgroupsField extends TextArea
{
    public FrequencyTalkgroupsField()
    {
        setPromptText("153.995=1, 154.175=2");
        setPrefRowCount(3);
        setPrefColumnCount(30);
        setWrapText(true);
        Tooltip tooltip = new Tooltip("Talkgroup or slot number that this stream uploads each channel frequency (MHz) " +
            "as, e.g. 153.995=1, 154.175=2. When this is filled in, calls on any other frequency aren't uploaded to " +
            "this stream. Leave it empty to upload every call with its own talkgroup.");
        tooltip.setWrapText(true);
        tooltip.setMaxWidth(420);
        setTooltip(tooltip);
    }

    /**
     * Checks the list and tells the user what is wrong with it.
     * @return true if the list is valid or empty
     */
    public boolean validate()
    {
        try
        {
            FrequencyTalkgroups.parse(getText());
            return true;
        }
        catch(IllegalArgumentException iae)
        {
            Alert alert = new Alert(Alert.AlertType.ERROR, iae.getMessage(), ButtonType.OK);
            alert.setTitle("Talkgroups by Frequency");
            alert.setHeaderText("The stream wasn't saved");

            if(getScene() != null)
            {
                alert.initOwner(getScene().getWindow());
            }

            alert.show();
            return false;
        }
    }
}
